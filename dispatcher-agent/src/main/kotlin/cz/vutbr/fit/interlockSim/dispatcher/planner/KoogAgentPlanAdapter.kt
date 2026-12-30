/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.CyclePromptCuts
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptCapture
import cz.vutbr.fit.interlockSim.dispatcher.agents.SingleAttemptDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.SkippedTrainsNote
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Duration
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeSource

/**
 * [DispatcherPlanner] backed by the Koog LLM agent, with no rule fallback (Issue #1413).
 *
 * Runs the DISPATCHER agent against a local Ollama model (via [KoogAgentFactory]). When the LLM
 * stalls (exceeds [inferenceTimeout]), throws, answers with nothing on a busy station, or is
 * skipped by an open [circuitBreaker], the cycle is **silent**: nothing acts, trains wait at STOP,
 * and the next cycle message names the skipped trains ([SkippedTrainsNote]; not with `PromptVariant.V2_REAL_CALLS`,
 * Issue #1804). Owner rulings R6 and
 * R7 of Goal 9B: no fallback acts. The rule-based dispatcher is absent from this class by
 * construction (`LlmRuntimeHasNoRuleFallbackArchitectureTest`), and an open breaker is not a second
 * way to end a run: the run watchdog's idle-work trigger ends a run that stays silent (#1485).
 *
 * ## Design
 *
 * - **Async**: [capabilities.isAsynchronous] is `true`; the Koog agent may suspend during
 *   LLM inference. This requires a pacing [cz.vutbr.fit.interlockSim.context.SimulationController]
 *   (e.g. [cz.vutbr.fit.interlockSim.dispatcher.DelegatingSimulationController]) — use with
 *   GUI-based examples only ([assertPlannerPacingCompatible] enforces this at startup).
 * - **Timeout guard**: [withTimeout] wraps each [KoogDispatchAgent.decideAsync] call with
 *   [inferenceTimeout]. A timeout is a silent cycle, [TickOutcome.TIMEOUT_NOOP] with
 *   [TimeoutNoOpCause.DEADLINE_MISS].
 * - **Lazy agent creation with warm-up**: the Koog agent is created on the first [plan]
 *   invocation via [KoogAgentFactory.createAgent] (a `suspend` function). As part of agent
 *   creation, [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelPrewarmer.warmUp]
 *   fires a minimal request to preload the configured model into Ollama memory — this happens
 *   *before* [withTimeout] starts, so cold model-load latency is absorbed here rather than
 *   inside the per-cycle timeout budget.
 *
 * ## Overload handling (Issue #1058)
 *
 * - **Circuit breaker**: [circuitBreaker] tracks consecutive server failures (a timeout, a transport
 *   failure or the catch-all exception, after any retry — see below; [SilentCycleCause.SERVER_FAILURES],
 *   Issue #1714). A cycle that failed while the server answered (iterations exhausted, a parse error,
 *   an answer with no tool call) records a success. Once [LlmCircuitBreaker.recordFailure] accumulates
 *   `failureThreshold` failures in a row, the breaker OPENs and [plan] skips the LLM call entirely
 *   for a cooldown window of simulation time — each skip a silent cycle, [TickOutcome.TIMEOUT_NOOP]
 *   with [TimeoutNoOpCause.CIRCUIT_OPEN] (Issue #1413) — so sustained
 *   LLM slowness stops paying a full [inferenceTimeout] stall on every tick. After the cooldown, a
 *   single HALF_OPEN probe cycle is attempted; success closes the breaker, failure re-opens it.
 *   The breaker grants exactly one in-flight probe at a time (see [LlmCircuitBreaker]'s
 *   "Single-probe guard"), and [plan] releases the claim in a `try/finally` so a cancelled probe
 *   cannot wedge the breaker in HALF_OPEN.
 * - **One bounded retry**: a plain (non-timeout) exception from `decideAsync` is retried exactly
 *   once within the same cycle — a timeout is never retried
 *   (retrying it would double the 30s stall, the opposite of what an overloaded system needs), and
 *   neither is a failed attempt that already emitted actuator actions (the emissions are posted;
 *   a retry could double-dispatch a second action for the same train). Only the cycle's final
 *   outcome (not each attempt) is reported to [circuitBreaker].
 * - **Log hygiene**: repeated skips while the breaker is OPEN log at `warn` once per open window and
 *   at `debug` afterwards — never a stack trace per tick.
 *
 * ## Cycle endings (Issue #1413)
 *
 * 1. LLM cycle completes **and the LLM acted via its actuator tools** this cycle (detected by
 *    the [sinkHolder] per-cycle emission counter — see the "How the LLM acted via tools is
 *    detected" section) → [TickOutcome.LLM_ACTIONS], or [TickOutcome.LLM_NO_OP] when *every*
 *    emission this cycle was `no_op` (Issue #834, required change 2). An empty returned list with
 *    tool side effects is the *normal, successful* outcome: `decideAsync` always returns empty
 *    (see [KoogDispatchAgentImpl]). **A failed cycle with a partial emission is classified the same
 *    way** (#1058 review round): the posted emissions are kept, no retry runs, a server failure still
 *    feeds [circuitBreaker], and the tick carries [TickRecord.failedAfterEmissionCause] (Issue #1714).
 * 2. LLM cycle completes, invoked no actuator tool, and the station is **idle** — no approved
 *    (active) trains and no unapproved (queued) trains (Issue #834) → [TickOutcome.LLM_NO_OP].
 *    See [isIdleStation] for the exact predicate and its [SimulationSnapshot.EMPTY] guard.
 * 3. LLM cycle completes, invoked no actuator tool, while every active train moves with a reserved
 *    path ahead and no train is queued (Issue #988, [allTrainsMovingWithPathAhead]) →
 *    [TickOutcome.LLM_SILENT_ALL_MOVING], an LLM success: an observation fact, not a rule judgment.
 * 4. LLM cycle completes, invoked no actuator tool, on any other station → an answer with no tool
 *    call, [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.NO_TOOL_CALL] (traffic-simulation-expert
 *    ruling on #1413, ending 3; `EMPTY_UNPARSEABLE` until Issue #1635). Until #1413 the rule fallback
 *    was consulted here as an oracle (#927: [TickOutcome.LLM_SILENT_NONACTIONABLE] or
 *    [TickOutcome.RULE_FALLBACK]); a predicate that decided "nothing legal to do" from the
 *    observation would bring that oracle back, so an empty answer on a busy station is degraded,
 *    never a success.
 * 5. LLM times out → [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.DEADLINE_MISS].
 * 6. LLM throws (after the one retry), or the agent cannot be created → a silent cycle whose cause
 *    [InferenceFailureClassifier] names from the exception (Issue #1635): [TickOutcome.TIMEOUT_NOOP]
 *    with [TimeoutNoOpCause.TRANSPORT], [TimeoutNoOpCause.ITERATIONS_EXHAUSTED],
 *    [TimeoutNoOpCause.EMPTY_UNPARSEABLE] (an unparseable reply) or [TimeoutNoOpCause.NO_TOOL_CALL]
 *    (a reply with neither text nor a tool call), else the catch-all [TickOutcome.LLM_EXCEPTION]
 *    (re-throws [CancellationException]). An agent-creation failure feeds [circuitBreaker] only when
 *    it is a transport failure (Issue #1635; see [LlmCircuitBreaker]).
 * 7. The breaker is OPEN → [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.CIRCUIT_OPEN]. The
 *    breaker check runs before agent creation (Issue #1635), so an open breaker creates no agent.
 *
 * Endings 2-7 return an empty decision list: nothing acts. Each is a silent cycle counted by its
 * [SilentCycleCause] in the run JSON. Every ending that showed the model a cycle message (1-6, but
 * not an agent-creation failure) counts the NEXT SECTION offers it left without a command on
 * [TickRecord.nextSectionOffers] (Issue #1302) and hands the skipped trains to the next cycle
 * message through [SkippedTrainsNote] (which `PromptVariant.V2_REAL_CALLS` does not render).
 *
 * ## A generation cut by `num_predict` acts on nothing (Issue #1342)
 *
 * Checked after every attempt, before the retry and before [handleSuccess]: when any `/api/chat`
 * reply of the cycle ended with `done_reason == "length"` (read by
 * [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaReplyObserver] into the cycle's
 * [OllamaCycleReplies]), the cycle is never retried (a retry doubles the stall), the circuit
 * breaker records a failure, and nothing acts in its place. Without an emission the
 * tick is [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.THINKING_TRUNCATED]; with one, the
 * emissions stand and classify the tick, as for any partial emission. This is R7 of Goal 9B for this
 * one cause: queued trains wait at their entry signal and moving trains keep their reserved paths.
 * After [LlmCircuitBreaker]'s threshold of consecutive cuts the breaker opens, and its skips are
 * silent cycles too (Issue #1413).
 *
 * **A cut reply's own payload acts on nothing.** Ollama's default branch can deliver a
 * `done_reason == "length"` reply that still carries a complete actuator tool call, and Koog's tool
 * loop would execute it inside [attemptInference] — the cap stops that generation before the model
 * finished reasoning, so its calls must not reach the queue. The actuator tools' emission funnel
 * (`agents.tools.emitOrRejectForCap` and `NoOpTool`) therefore refuses a call while
 * [OllamaCycleReplies.lastReplyCut] holds (the reply whose payload is on stage was cut), sealing
 * the cut reply's payload at the emission. A decision the model made in a *complete* reply of the
 * same cycle — before the cut reply or after the cut reply's calls were refused — was fully
 * generated and still stands. The refusal carries no rejection code (a cut is a generation fault, not an
 * argument error) and the loop may still send the refusal back as tool traffic under the pinned
 * Koog 1.5.0; the breaker failure below bounds that overhead.
 *
 * ## How "the LLM acted via tools" is detected
 *
 * [SinkHolder.resetCycleEmissionCount] is called at the top of [plan] — before every early exit
 * and before [KoogDispatchAgent.decideAsync] — and [SinkHolder.actedThisCycle] immediately after
 * the attempt. The counter is incremented by each actuator-tool [SinkHolder.emit] during the
 * LLM's tool-calling loop. This
 * counts [SinkHolder.emit] **calls**, not queue **contents**, so it is immune to the kDisco sim
 * thread draining the queue between the two samples — the false-negative window that an
 * `ActuatorCommandQueue.approximateSize` before/after delta could not close under the production
 * decoupled driver/sim threading model (the driver runs on the `dispatcher-agent-driver` daemon
 * thread; `ShuntingLoop.iteration` drains the queue on the kDisco sim thread; there is no strict
 * handshake between them, only [cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver]'s
 * polling-based snapshot wait). A slow local-Ollama cycle can therefore overlap several sim
 * iterations, and a content-delta could read "no change" after the sim drained the LLM's
 * already-posted decision — the call counter cannot, because draining does not decrement it.
 *
 * The counter lives on the [sinkHolder] shared with [KoogAgentFactory] (which installs the
 * queue-posting wrapper on `sinkHolder.current`), so the same instance both routes emissions to
 * the queue and records that they happened.
 *
 * Since Issue #1413 a detection miss (e.g. a tool post rejected by queue backpressure, so no call
 * is counted) only misclassifies the cycle as silent: no fallback acts on top of it any more.
 *
 * ## Thread safety
 *
 * [getOrCreateAgent] uses a [kotlinx.coroutines.sync.Mutex] to serialize concurrent
 * initializations — exactly one [KoogAgentFactory.createAgent] call is made even if [plan]
 * is invoked from multiple coroutines simultaneously. Subsequent calls read the cached
 * [agent] via the `@Volatile` fast-path without lock contention.
 *
 * @param agentFactory   Per-context factory for building the Koog dispatch agent (scoped).
 * @param context        Simulation context passed to [KoogAgentFactory.createAgent] for
 *                       topology serialization and snapshot tooling.
 * @param inferenceTimeout Maximum wall-clock time to wait for a single LLM response before
 *                       the cycle ends silent. Production passes the run's model profile value
 *                       (`ExampleRegistry`); the default is the default profile's (Issue #1633), never a code constant.
 * @param correlationCycles The context's correlation-cycle clock (Issue #1620). This adapter advances it
 *                       ([CorrelationCycleCounter.advance]) before each LLM inference call and on a circuit-breaker
 *                       skip, so the decisions handed over in the cycle carry its tick index.
 * @param sinkHolder     Per-context [SinkHolder] shared with [KoogAgentFactory]. The factory
 *                       installs the queue-posting wrapper on its `current`; this adapter reads
 *                       its per-cycle emission counter to detect whether the LLM acted via tools
 *                       (see the "How the LLM acted via tools is detected" section).
 * @param cycleHistory   Bounded history of previous cycles, rendered into the next cycle's
 *                       prompt by the agent. Defaults to a disabled history, reproducing the
 *                       previous stateless-per-cycle behaviour. Its [CycleHistory.skippedTrainsNote]
 *                       carries the skipped-trains note to the next cycle message (Issue #1413).
 * @param circuitBreaker Guards against sustained LLM overload — see "Overload handling" above.
 *                       Defaults to a fresh breaker with the class default threshold/cooldown.
 * @param nextSectionOfferCounter Counts the NEXT SECTION offers a cycle left unrequested, for
 *                       [TickRecord.nextSectionOffers] and the skipped-trains note (Issues #1302 and
 *                       #1413 — see [countNextSectionOffers]). Defaults to [NextSectionOfferCounter.LIVE].
 * @param emergencyQueue The arm's emergency queue (Issue #1484): a cycle that hit its deadline, failed or was cut
 *                       after its tool posted an emergency command there is an acting cycle, not a silent one (see
 *                       "An emergency post is the cycle's act"). `null`: no emergency channel, nothing changes.
 * @param emergencyQueueSource Where the arm's emergency queue is read when [emergencyQueue] is `null` (Issue #1639):
 *                       the production LLM planner is built before the applier that owns the queue, so it reads
 *                       the queue the wiring published, at each cycle. Defaults to no queue.
 *
 * ## An emergency post is the cycle's act (Issue #1484; traffic-simulation-expert ruling on `TIMEOUT_WITH_EMERGENCY`)
 *
 * A restricting command a tool of the cycle posted to the emergency channel ([emergencyQueue], through
 * `EmergencyPoster`) is an emission of the cycle, like a posted actuator action. On the three inference endings that
 * would otherwise be silent (timeout, exception, a `num_predict` cut), one guard,
 * `actedThisCycle() || emergency posts of this cycle > 0`, keeps the posted commands and suppresses the retry:
 * the emergency command commits at its D with author `LLM`.
 * A timeout or a cut with such a post is [TickOutcome.TIMEOUT_WITH_EMERGENCY] (a cut also `generationCut`); an
 * exception keeps [outcomeFromEmissions]. The cycle's posts are counted as the queue's accepted `LLM` posts since
 * a mark taken after [CorrelationCycleCounter.advance] at the cycle's start: `EMERGENCY_SYSTEM` posts,
 * posts of an earlier cycle and a post the MANUAL gate dropped before the queue never count; a post refused later
 * at D still does.
 * Not on the agent-creation failure or the circuit-breaker skip: no inference ran there. No V1 tool posts yet (SP11).
 *
 * The gap #1484 left (a later timed-out cycle ran the fallback, whose `SetRoute` lifted an emergency latch) is closed
 * by #1413: no fallback acts any more.
 */
class KoogAgentPlanAdapter(
	private val agentFactory: KoogAgentFactory,
	private val context: DefaultSimulationContext,
	private val inferenceTimeout: Duration =
		Duration.ofSeconds(DispatcherModelProfiles.shipped.defaultProfile().inferenceTimeoutSeconds),
	private val correlationCycles: CorrelationCycleCounter,
	private val sinkHolder: SinkHolder,
	private val cycleHistory: CycleHistory = CycleHistory(capacity = 0),
	val circuitBreaker: LlmCircuitBreaker = LlmCircuitBreaker(),
	private val nextSectionOfferCounter: NextSectionOfferCounter = NextSectionOfferCounter.LIVE,
	private val emergencyQueue: EmergencyCommandQueue? = null,
	private val emergencyQueueSource: () -> EmergencyCommandQueue? = { null },
	/**
	 * The diagnostic capture (Issue #1727): `null`, the default of a run without `-D`, records nothing. The adapter is
	 * one run's planner, so it takes one run directory of the capture ([PromptCapture.beginRun]).
	 */
	promptCapture: PromptCapture? = PromptCapture.active
) : DispatcherPlanner {
	// The capture never fails a run: a directory that cannot start switches this run's capture off (logged).
	private val runCapture: PromptCapture.RunCapture? =
		promptCapture?.let { capture -> runCatching { capture.beginRun() }.getOrNull() }

	companion object {
		private val logger = KotlinLogging.logger {}

		/** Human-readable name identifying this planner. */
		const val PLANNER_NAME = "KoogAgent"

		/**
		 * The [TimeoutNoOpCause] of each [InferenceFailureClassifier] cause other than the catch-all
		 * [SilentCycleCause.EXCEPTION], which stays [TickOutcome.LLM_EXCEPTION] (Issue #1635).
		 */
		private val FAILURE_TIMEOUT_NOOP_CAUSES: Map<SilentCycleCause, TimeoutNoOpCause> =
			mapOf(
				SilentCycleCause.NO_TOOL_CALL to TimeoutNoOpCause.NO_TOOL_CALL,
				SilentCycleCause.PARSE_ERROR to TimeoutNoOpCause.EMPTY_UNPARSEABLE,
				SilentCycleCause.TRANSPORT to TimeoutNoOpCause.TRANSPORT,
				SilentCycleCause.ITERATIONS_EXHAUSTED to TimeoutNoOpCause.ITERATIONS_EXHAUSTED
			)
	}

	/**
	 * Fan-out target for every [PlannerTickListener] registered via [addTickListener] — the sole
	 * reporting seam of this adapter since Issue #713 retired the legacy two-callback
	 * cycle-listener slot.
	 *
	 * A [CompositeTickListener] rather than a single nullable slot: [cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver]
	 * registers its own attribution listener unconditionally in its `init` block, and a single
	 * slot meant a caller that registered a listener first had it silently discarded (Issue #843).
	 * [addTickListener] lets any number of listeners join without displacing each other —
	 * [MeasuringPlanAdapter] and the driver's attribution listener now share this one seam.
	 */
	private val tickListeners = CompositeTickListener()

	/**
	 * Registers [listener] to be notified after every dispatch cycle with the full [TickOutcome]
	 * taxonomy, alongside any other listener already registered (e.g.
	 * [cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver]'s own attribution listener).
	 *
	 * Thread-safe: backed by [CompositeTickListener]'s `CopyOnWriteArrayList`.
	 */
	fun addTickListener(listener: PlannerTickListener) {
		tickListeners.addListener(listener)
	}

	/**
	 * One-line circuit-breaker status for end-of-run summaries (#1058 review round) — delegates
	 * to [circuitBreaker.summaryLine]. [MeasuringPlanAdapter.logFinalSummary] logs it next to its
	 * own metrics line, so a run that spent its lifetime skipping the LLM is distinguishable in
	 * the log from one whose LLM answered every cycle.
	 */
	fun circuitBreakerSummaryLine(): String = circuitBreaker.summaryLine()

	override val capabilities: PlannerCapabilities =
		PlannerCapabilities(
			name = PLANNER_NAME,
			isAsynchronous = true,
			maxSpeedMultiplier = PlannerCapabilities.AGENT_MAX_SPEED_MULTIPLIER
		)

	/**
	 * Lazily-created Koog dispatch agent, guarded by [agentInitMutex].
	 *
	 * `null` until the first [plan] call; `@Volatile` for safe publication after the mutex is
	 * released so the fast path in [getOrCreateAgent] can skip the lock once initialized.
	 * [releaseAgent] also takes [agentInitMutex] (#1096 review round) so the create-vs-release
	 * race the review's finding 2 flagged is impossible by construction — mutual exclusion,
	 * not a detect-and-roll-back generation counter.
	 */
	@Volatile
	private var agent: KoogDispatchAgent? = null

	/** Ensures exactly one concurrent [KoogAgentFactory.createAgent] call (suspend-friendly). */
	private val agentInitMutex = Mutex()

	/**
	 * [LlmCircuitBreaker.openCount] at the last skip logged at `warn`. Lets [logBreakerSkip] tell
	 * "still the same open window" (log at `debug`) from "a new open window" (log at `warn`) without
	 * the breaker itself needing to know about logging.
	 */
	@Volatile
	private var lastWarnedOpenCount: Long = 0L

	/** Outcome of one attempt at [KoogDispatchAgent.decideAsync], wrapped for [attemptInference]'s callers. */
	private sealed class InferenceAttempt {
		abstract val latencyMs: Long

		data class Success(
			val decisions: List<HighLevelCommand>,
			override val latencyMs: Long
		) : InferenceAttempt()

		data class TimedOut(
			override val latencyMs: Long
		) : InferenceAttempt()

		data class Failed(
			val exception: Exception,
			override val latencyMs: Long
		) : InferenceAttempt()
	}

	/**
	 * Runs one [KoogDispatchAgent.decideAsync] call under [inferenceTimeout], converting a timeout
	 * or a plain exception into an [InferenceAttempt] rather than throwing — the caller ([plan])
	 * decides whether to retry and feeds the [circuitBreaker]. A [CancellationException]
	 * that is not a timeout still propagates: it means the parent coroutine was cancelled, not that
	 * this attempt failed.
	 */
	private suspend fun attemptInference(
		agent: KoogDispatchAgent,
		observation: DispatchObservation,
		mark: TimeSource.Monotonic.ValueTimeMark,
		replies: OllamaCycleReplies
	): InferenceAttempt =
		try {
			// The cycle's replies ride in the coroutine context, where OllamaReplyObserver's hook
			// finds them (Issue #1342).
			val decisions =
				withContext(replies + (cyclePromptCuts ?: CyclePromptCuts()) + (cycleCapture ?: EmptyCoroutineContext)) {
					withTimeout(inferenceTimeout.toMillis()) { agent.decideAsync(observation) }
				}
			InferenceAttempt.Success(decisions, mark.elapsedNow().inWholeMilliseconds)
		} catch (e: TimeoutCancellationException) {
			InferenceAttempt.TimedOut(mark.elapsedNow().inWholeMilliseconds)
		} catch (e: CancellationException) {
			// Issue #1727: a stop cancels the inference in flight; the cycle's capture is written out marked
			// interrupted before the cancellation propagates, so a stopped diagnostic run keeps its last cycle.
			cycleCapture?.finishInterrupted()
			cycleCapture = null
			throw e
		} catch (e: Exception) {
			InferenceAttempt.Failed(e, mark.elapsedNow().inWholeMilliseconds)
		}

	/**
	 * Produces dispatch decisions by consulting the Koog LLM agent. Every ending without a command
	 * is a silent cycle that returns an empty list — see "Cycle endings" above (Issue #1413).
	 *
	 * ## Latency measurement (Issue #834, SP2c.11)
	 *
	 * Every listener registered via [addTickListener] receives a latency figure via
	 * [TickRecord.latencyMs], measured with a monotonic clock ([TimeSource.Monotonic]) around the
	 * `withTimeout { a.decideAsync(observation) }` call only — deliberately **not** the whole
	 * `plan()` attempt. Including [getOrCreateAgent] would fold the one-time
	 * `OllamaModelPrewarmer.warmUp` cost into the very first cycle's sample, making it a durable
	 * outlier that skews every run's p95. The mark is taken right before `withTimeout` starts (the
	 * cheap `correlationCycles`/`sinkHolder` bookkeeping calls before it are negligible next to an LLM
	 * round-trip) so the measured window is, as closely as this call boundary allows, the
	 * inference itself.
	 *
	 * Every cycle ending that reached the measured window reports a latency computed from that same
	 * mark:
	 * - **success** / **idle no-op**: elapsed time once `withTimeout` returns.
	 * - **timeout** (including one after a partial emission): elapsed time at the moment
	 *   [TimeoutCancellationException] is caught — this is not a missing measurement, it IS the
	 *   deadline, and is exactly as real and reportable as any other cycle's latency.
	 * - **exception** (including one after a partial emission): elapsed time at the moment the
	 *   exception is caught, when it was thrown from inside the measured window (the common case —
	 *   a network or parsing failure during `decideAsync`).
	 *
	 * The two endings that never reach the window — a [getOrCreateAgent] failure and a
	 * circuit-breaker skip (Issue #1058) — report `null` for [TickRecord.latencyMs]: no mark
	 * exists because inference was never attempted, honestly reporting "no cycle latency exists"
	 * rather than inventing a number for work that was never attempted.
	 *
	 * @param observation Read-only snapshot of the current railway network state.
	 * @return Non-null list of decisions; empty on every silent ending.
	 */
	override suspend fun plan(observation: DispatchObservation): List<HighLevelCommand> {
		// Zero the per-cycle emission counter at the start of EVERY cycle — LLM attempt, breaker
		// skip, or agent-creation failure — so actedThisCycle()/emittedActionsThisCycle() reflect
		// only this cycle (#1058 review round). Without this, a cycle cancelled mid-inference
		// leaves its partial emissions behind and the NEXT cycle's early exits would report the
		// previous cycle's actions as their own.
		sinkHolder.resetCycleEmissionCount()
		cycleReplies = null
		cyclePromptCuts = null
		// Issue #1635: the breaker check runs before agent creation, so an open breaker also spares the
		// creation (and its Ollama warm-up) that a down Ollama would fail on every cycle.
		if (!circuitBreaker.shouldAttempt(observation.snapshot.simTime)) {
			// Sustained overload (Issue #1058): the breaker is OPEN and the cooldown has not
			// elapsed yet. Skip the LLM call entirely — no withTimeout stall — but still advance
			// the correlation cycle so AgentLoopDriver's postAll and Sp2c21MetricsRecorder's
			// tickIndex stay aligned across consecutive OPEN-window skips (#1073 review round).
			// latencyMs is null: no inference was attempted this cycle, exactly like the
			// getOrCreateAgent-failure case.
			correlationCycles.advance()
			logBreakerSkip(observation.snapshot.simTime)
			// Issue #1413: a silent cycle with its own cause; no inference ran and no message was shown.
			reportTick(
				TickOutcome.TIMEOUT_NOOP,
				observation.snapshot.simTime,
				latencyMs = null,
				timeoutNoOpCause = TimeoutNoOpCause.CIRCUIT_OPEN
			)
			return emptyList()
		}

		// Release the HALF_OPEN probe claim if this cycle ends without reaching a breaker verdict
		// (e.g. the parent coroutine is cancelled mid-inference, or agent creation failed by a
		// non-transport exception) — a no-op on every normal path, where recordSuccess/recordFailure
		// have already cleared it. Without the release, the breaker would grant no probe ever again
		// while stuck in HALF_OPEN (#1058 review round).
		try {
			val a = createAgentOrReportFailure(observation) ?: return emptyList()
			return planWithAgent(a, observation)
		} finally {
			circuitBreaker.abandonProbe()
		}
	}

	/**
	 * The cached agent, or `null` after reporting a failed creation as a silent cycle.
	 *
	 * Agent creation gets its own narrow try/catch, deliberately NOT wrapping the rest of the
	 * cycle: createAgent runs OllamaModelPrewarmer.warmUp — real network I/O that can fail —
	 * and if that call sat outside a try its exception would escape plan() altogether,
	 * propagating out of AgentLoopDriver.runCycle() into a daemon thread with no
	 * uncaught-exception handler and killing the dispatcher for the rest of the run. A creation
	 * failure is an ordinary silent cycle like any other LLM failure (Issue #1413), classified by
	 * [InferenceFailureClassifier] (Issue #1635), and `agent` stays null so the next cycle retries.
	 * A [SilentCycleCause.TRANSPORT] failure feeds [circuitBreaker] (Issue #1635, see
	 * [LlmCircuitBreaker]'s "Agent-creation failures"); any other creation failure does not.
	 *
	 * Issue #999: a tick-listener throw can no longer reach this catch — [CompositeTickListener]
	 * isolates every delegate — so it only ever sees agent-creation failures.
	 */
	private suspend fun createAgentOrReportFailure(observation: DispatchObservation): KoogDispatchAgent? =
		try {
			getOrCreateAgent()
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			val cause = InferenceFailureClassifier.classify(e, replies = null)
			logger.warn(e) {
				"KoogAgentPlanAdapter: creating the LLM agent failed ($cause) — the cycle is silent, nothing acts " +
					"(simTime=${observation.snapshot.simTime})"
			}
			if (cause == SilentCycleCause.TRANSPORT) circuitBreaker.recordFailure(observation.snapshot.simTime)
			// No cycle message was shown, so no offer is counted (countOffersFrom = null).
			reportSilentFailure(cause, observation.snapshot.simTime, latencyMs = null)
			null
		}

	/** The inference part of [plan], after the breaker granted the cycle and the agent exists. */
	private suspend fun planWithAgent(
		a: KoogDispatchAgent,
		observation: DispatchObservation
	): List<HighLevelCommand> {
		// Advance the correlation-map cycle counter before the LLM cycle so every decision
		// posted by actuator tools during decideAsync receives the correct tick index.
		correlationCycles.advance()
		// Issue #1484: the mark of the cycle's emergency posts, taken at its start (see "An emergency post is the
		// cycle's act").
		emergencyPostMark = acceptedLlmEmergencyPosts()
		// Latency mark starts here, deliberately after agent creation — see "Latency
		// measurement" above.
		val cycleStart = TimeSource.Monotonic.markNow()

		// A fresh sink per cycle, so a cut never leaks into the next cycle (Issue #1342).
		val replies = OllamaCycleReplies()
		cycleReplies = replies
		// Issue #1637: the cycle message records its cut parts here.
		cyclePromptCuts = CyclePromptCuts()
		// Issue #1727: the diagnostic capture of this cycle, written at its end ([reportTick]).
		// No suspension may sit between here and the capture's finish in reportTick (the stopped-run flush lives
		// in the inference's cancellation catch), or a stopped run loses its window (Issue #1727).
		cycleCapture = runCapture?.beginCycle()
		var attempt = attemptInference(a, observation, cycleStart, replies)
		if (replies.generationCut) {
			return reportCutCycle(attempt, observation)
		}
		// Issue #1484: an emergency post is an emission too; no retry after it either.
		if (attempt is InferenceAttempt.Failed &&
			a !is SingleAttemptDispatchAgent &&
			!sinkHolder.actedThisCycle() &&
			!postedEmergencyThisCycle()
		) {
			// One bounded retry (Issue #1058) on a plain failure only — never on a timeout,
			// which would double the 30s stall the breaker exists to avoid, and never after a
			// partial emission: those actions are already posted, and a retry could
			// double-dispatch a second action for the same train. Never for an agent that declines it
			// (SingleAttemptDispatchAgent: the JSON-plan mode has no repair call). Only the cycle's final
			// outcome (this retry included) is reported to the circuit breaker below.
			attempt = attemptInference(a, observation, cycleStart, replies)
			if (replies.generationCut) {
				return reportCutCycle(attempt, observation)
			}
		}

		return when (val result = attempt) {
			is InferenceAttempt.Success -> {
				circuitBreaker.recordSuccess()
				handleSuccess(result.decisions, result.latencyMs, observation)
			}

			is InferenceAttempt.TimedOut -> {
				recordFailureAndEndCycle(
					latencyMs = result.latencyMs,
					observation = observation,
					exception = null,
					cause = SilentCycleCause.TIMEOUT
				) {
					"KoogAgentPlanAdapter: LLM timed out after ${inferenceTimeout.toSeconds()}s — " +
						"the cycle is silent, nothing acts (simTime=${observation.snapshot.simTime})"
				}
			}

			is InferenceAttempt.Failed -> {
				recordFailureAndEndCycle(
					latencyMs = result.latencyMs,
					observation = observation,
					exception = result.exception,
					// Issue #1635: the exception names the cause; LLM_EXCEPTION stays the catch-all.
					cause = InferenceFailureClassifier.classify(result.exception, cycleReplies)
				) {
					"KoogAgentPlanAdapter: LLM call failed — the cycle is silent, nothing acts " +
						"(simTime=${observation.snapshot.simTime})"
				}
			}
		}
	}

	/**
	 * The success-path branching (acted via tools / idle station / all-moving / empty plan) that used to sit inline in
	 * [plan] — extracted so [plan] can reach it after either a first-try or a retried [InferenceAttempt.Success], both
	 * indistinguishable from here on.
	 *
	 * Written as a subjectless `when` (Sonar kotlin:S6511) so the four endings read as the
	 * dispatch table they are; each arm delegates to a named branch fun that owns its own
	 * logging and tick report.
	 *
	 * @param latencyMs Elapsed time of whichever attempt succeeded, from [attemptInference]'s mark.
	 */
	private fun handleSuccess(
		decisions: List<HighLevelCommand>,
		latencyMs: Long,
		observation: DispatchObservation
	): List<HighLevelCommand> =
		when {
			// KTL B2: an emergency post of the cycle is an action, as on the failure paths.
			sinkHolder.actedThisCycle() || decisions.isNotEmpty() || postedEmergencyThisCycle() -> {
				reportActedCycle(decisions, latencyMs, observation)
			}

			isIdleStation(observation) -> {
				reportIdleStationNoOp(latencyMs, observation)
			}

			allTrainsMovingWithPathAhead(observation) -> {
				reportAllMovingSilent(latencyMs, observation)
			}

			else -> {
				reportNoToolCallCycle(latencyMs, observation)
			}
		}

	/**
	 * The [handleSuccess] arm for a cycle that acted — via actuator tools (the emissions were
	 * already posted to the queue through sinkHolder.current) and/or by returning decisions
	 * directly. Either way the LLM did its job this cycle. An empty returned list with tool emissions is the
	 * normal, successful outcome: decideAsync always returns empty (see KoogDispatchAgentImpl); the load-bearing
	 * signal is the emission counter.
	 *
	 * The `decisions.isNotEmpty()` disjunct in [handleSuccess] is therefore dead-on-purpose
	 * under the current KoogDispatchAgentImpl: decideAsync posts every decision through actuator
	 * tools and returns an empty list, so `decisions` is always empty here. It is kept as a
	 * defensive guard against a future decideAsync that returns decisions directly (the
	 * contract allows it — `plan` returns `List<HighLevelCommand>`); if that ever ships, this
	 * disjunct is what makes those decisions count instead of an empty plan. Do not
	 * reason about it as a live path today.
	 *
	 * The emitted actions further split LLM_ACTIONS from LLM_NO_OP (Issue #834, required
	 * change 2): a cycle whose only tool emission(s) were an explicit no_op is a no-op tick,
	 * not an action tick, even though actedThisCycle() is true for both (see SinkHolder's KDoc
	 * on why no_op counts as "acted" for the double-dispatch guard). The classifier is shared
	 * with the failure path ([outcomeFromEmissions]) so the two cannot drift apart.
	 */
	private fun reportActedCycle(
		decisions: List<HighLevelCommand>,
		latencyMs: Long,
		observation: DispatchObservation
	): List<HighLevelCommand> {
		val outcome = outcomeFromEmissions()
		logger.debug {
			"KoogAgentPlanAdapter: LLM cycle acted via tools " +
				"(emitted=${sinkHolder.actedThisCycle()}, returned=${decisions.size}) " +
				"(simTime=${observation.snapshot.simTime})"
		}
		reportTick(outcome, observation.snapshot.simTime, latencyMs, countOffersFrom = observation)
		return decisions
	}

	/**
	 * The [handleSuccess] arm for a silent cycle on an idle station — no active or queued
	 * trains, so there is genuinely nothing to dispatch. This is a correct, healthy outcome
	 * (Issue #834), not a failure: report it as LLM_NO_OP.
	 */
	private fun reportIdleStationNoOp(
		latencyMs: Long,
		observation: DispatchObservation
	): List<HighLevelCommand> {
		logger.debug {
			"KoogAgentPlanAdapter: LLM cycle produced no decisions and no tool emissions on " +
				"an idle station (no active or queued trains) — reporting LLM_NO_OP " +
				"(simTime=${observation.snapshot.simTime})"
		}
		reportTick(TickOutcome.LLM_NO_OP, observation.snapshot.simTime, latencyMs, countOffersFrom = observation)
		return emptyList()
	}

	/**
	 * The [handleSuccess] arm for a silent cycle while every active train is moving with a
	 * reserved path ahead and nobody is queued (Issue #988) — nothing needed dispatching.
	 * Score it as an LLM success.
	 */
	private fun reportAllMovingSilent(
		latencyMs: Long,
		observation: DispatchObservation
	): List<HighLevelCommand> {
		logger.debug {
			"KoogAgentPlanAdapter: LLM cycle produced no decisions and no tool emissions while all " +
				"trains move with a path ahead — reporting LLM_SILENT_ALL_MOVING " +
				"(simTime=${observation.snapshot.simTime})"
		}
		reportTick(
			TickOutcome.LLM_SILENT_ALL_MOVING,
			observation.snapshot.simTime,
			latencyMs,
			countOffersFrom = observation
		)
		return emptyList()
	}

	/**
	 * The [handleSuccess] arm for a silent answer on a station that is neither idle nor all-moving
	 * (Issue #1413, ending 3 of the traffic-simulation-expert ruling): a well-formed answer with no
	 * tool call, [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.NO_TOOL_CALL] (Issue #1635; until
	 * then `EMPTY_UNPARSEABLE`). Nothing acts; the trains the cycle message offered a NEXT SECTION are
	 * named in the next message.
	 */
	private fun reportNoToolCallCycle(
		latencyMs: Long,
		observation: DispatchObservation
	): List<HighLevelCommand> {
		logger.debug {
			"KoogAgentPlanAdapter: LLM cycle produced no decisions and no tool emissions on a busy station — " +
				"an answer with no tool call, nothing acts (simTime=${observation.snapshot.simTime})"
		}
		reportTick(
			TickOutcome.TIMEOUT_NOOP,
			observation.snapshot.simTime,
			latencyMs,
			countOffersFrom = observation,
			timeoutNoOpCause = TimeoutNoOpCause.NO_TOOL_CALL
		)
		return emptyList()
	}

	/**
	 * The shared failure-branch sequence for [plan]'s TimedOut/Failed endings (extracted in the
	 * #1058 review round — the two branches were near-identical and must not drift apart):
	 * name the cause, report it to [circuitBreaker] (a failure for [SilentCycleCause.SERVER_FAILURES],
	 * a success otherwise, Issue #1714), then end the cycle.
	 *
	 * - The cycle already emitted (an actuator action or an accepted emergency post): the posted
	 *   emissions stand and classify the tick ([outcomeFromEmissions]; a timeout after an emergency
	 *   post is [TickOutcome.TIMEOUT_WITH_EMERGENCY], Issue #1484). The LLM did act this cycle; the
	 *   tick names the failure's cause in [TickRecord.failedAfterEmissionCause] (Issue #1714).
	 * - Otherwise a silent cycle (Issue #1413): a timeout is [TickOutcome.TIMEOUT_NOOP] with
	 *   [TimeoutNoOpCause.DEADLINE_MISS], an exception the cause [InferenceFailureClassifier] names
	 *   ([reportSilentFailure], Issue #1635). Nothing acts.
	 *
	 * Both count the cycle's NEXT SECTION offers: the model was shown the cycle message.
	 *
	 * @param latencyMs Elapsed time of the failed attempt, from [attemptInference]'s mark — for a
	 *   timeout, the elapsed time IS the deadline (see [plan]'s "Latency measurement" KDoc).
	 * @param observation The cycle's own observation.
	 * @param exception The failure's exception, or `null` for a timeout — attached to the warn line
	 *   this cycle logs, so a real failure's stack trace is never lost.
	 * @param cause The failure's cause: [SilentCycleCause.TIMEOUT] for a timeout, else the cause
	 *   [InferenceFailureClassifier] names for [exception] (it never names TIMEOUT).
	 * @param silentWarnMessage Branch-specific warn message, logged on the silent path. The
	 *   partial-emission path logs its own message instead.
	 */
	private fun recordFailureAndEndCycle(
		latencyMs: Long,
		observation: DispatchObservation,
		exception: Throwable?,
		cause: SilentCycleCause,
		silentWarnMessage: () -> String
	): List<HighLevelCommand> {
		val timedOut = cause == SilentCycleCause.TIMEOUT
		// Issue #1714 (F1): only a server failure feeds the breaker; a cycle the server answered is a success.
		if (cause in SilentCycleCause.SERVER_FAILURES) {
			circuitBreaker.recordFailure(observation.snapshot.simTime)
		} else {
			circuitBreaker.recordSuccess()
		}
		val emergencyPosted = postedEmergencyThisCycle()
		if (sinkHolder.actedThisCycle() || emergencyPosted) {
			logger.warn(exception) {
				"KoogAgentPlanAdapter: LLM cycle failed after a partial emission ($cause) — keeping the " +
					"emitted actions, no retry (simTime=${observation.snapshot.simTime})"
			}
			// Issue #1484: a timeout after an emergency post is TIMEOUT_WITH_EMERGENCY, ahead of the emission outcome.
			val outcome = if (timedOut && emergencyPosted) TickOutcome.TIMEOUT_WITH_EMERGENCY else outcomeFromEmissions()
			reportTick(
				outcome,
				observation.snapshot.simTime,
				latencyMs,
				countOffersFrom = observation,
				failedAfterEmissionCause = cause
			)
			return emptyList()
		}
		logger.warn(exception) { silentWarnMessage() }
		if (timedOut) {
			reportTick(
				TickOutcome.TIMEOUT_NOOP,
				observation.snapshot.simTime,
				latencyMs,
				countOffersFrom = observation,
				timeoutNoOpCause = TimeoutNoOpCause.DEADLINE_MISS
			)
		} else {
			reportSilentFailure(cause, observation.snapshot.simTime, latencyMs, countOffersFrom = observation)
		}
		return emptyList()
	}

	/**
	 * Reports a silent cycle that failed by an exception under its [cause] (Issue #1635):
	 * [SilentCycleCause.EXCEPTION] as [TickOutcome.LLM_EXCEPTION], every other cause as
	 * [TickOutcome.TIMEOUT_NOOP] with the [TimeoutNoOpCause] that [SilentCycleCause.ofTimeoutNoOpCause]
	 * maps back to it.
	 */
	private fun reportSilentFailure(
		cause: SilentCycleCause,
		simTime: Double,
		latencyMs: Long?,
		countOffersFrom: DispatchObservation? = null
	) {
		val timeoutNoOpCause = FAILURE_TIMEOUT_NOOP_CAUSES[cause]
		if (timeoutNoOpCause == null) {
			reportTick(TickOutcome.LLM_EXCEPTION, simTime, latencyMs, countOffersFrom = countOffersFrom)
		} else {
			reportTick(
				TickOutcome.TIMEOUT_NOOP,
				simTime,
				latencyMs,
				countOffersFrom = countOffersFrom,
				timeoutNoOpCause = timeoutNoOpCause
			)
		}
	}

	/**
	 * The cycle ending for a generation cut by the model profile's `num_predict` (Issue #1342) —
	 * see the class KDoc's "A generation cut by `num_predict` acts on nothing". Whatever the attempt
	 * returned (an answer, a failure on the cut reply, or a timeout after a cut reply), the cut is
	 * what left the cycle without a usable answer.
	 *
	 * Records a circuit-breaker failure (the cut spent the cycle's budget for nothing). A cycle that
	 * already emitted keeps its emissions and is reported through [outcomeFromEmissions], exactly as
	 * the partial-emission arm of [recordFailureAndEndCycle]; after the emission seal those
	 * emissions always came from complete replies of the cycle. Otherwise the tick is
	 * [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.THINKING_TRUNCATED], and nothing acts: no
	 * retry, an empty decision list.
	 *
	 * Both arms count the cycle's NEXT SECTION offers with [countOffersFrom], like every ending that
	 * showed the model a cycle message (Issues #1302 and #1413). Counts nothing only when the count
	 * threw — see [countNextSectionOffers].
	 *
	 * Both arms report [TickRecord.generationCut] on their tick (the owner ruling of the
	 * 2026-11-27 round): [DefaultDispatcherRunRecorder] counts the cut cycles into
	 * [DispatcherRunSnapshot.generationCutCycles], so a run JSON names every cycle a cut hit
	 * regardless of the outcome its emissions classified.
	 */
	private fun reportCutCycle(
		attempt: InferenceAttempt,
		observation: DispatchObservation
	): List<HighLevelCommand> {
		val simTime = observation.snapshot.simTime
		circuitBreaker.recordFailure(simTime)
		val emergencyPosted = postedEmergencyThisCycle()
		if (sinkHolder.actedThisCycle() || emergencyPosted) {
			logger.warn {
				"KoogAgentPlanAdapter: LLM generation was cut by num_predict after an emission — keeping " +
					"the emitted actions, no retry (simTime=$simTime)"
			}
			reportTick(
				// Issue #1484: a cut after an emergency post is TIMEOUT_WITH_EMERGENCY, never TIMEOUT_NOOP.
				if (emergencyPosted) TickOutcome.TIMEOUT_WITH_EMERGENCY else outcomeFromEmissions(),
				simTime,
				attempt.latencyMs,
				countOffersFrom = observation,
				generationCut = true,
				failedAfterEmissionCause = SilentCycleCause.THINKING_TRUNCATED
			)
			return (attempt as? InferenceAttempt.Success)?.decisions ?: emptyList()
		}
		logger.warn {
			"KoogAgentPlanAdapter: LLM generation was cut by num_predict (done_reason=length) — the " +
				"cycle acts on nothing, no retry (simTime=$simTime)"
		}
		reportTick(
			TickOutcome.TIMEOUT_NOOP,
			simTime,
			attempt.latencyMs,
			countOffersFrom = observation,
			timeoutNoOpCause = TimeoutNoOpCause.THINKING_TRUNCATED,
			generationCut = true
		)
		return emptyList()
	}

	/**
	 * The reply sink of the cycle in progress (Issue #1635): read by [reportTick] for
	 * [TickRecord.ollamaReplies] and by [InferenceFailureClassifier]; `null` before an inference starts.
	 */
	@Volatile
	private var cycleReplies: OllamaCycleReplies? = null

	/** The prompt cuts of the cycle in progress (Issue #1637), read by [reportTick]; `null` before an inference starts. */
	@Volatile
	private var cyclePromptCuts: CyclePromptCuts? = null

	/** The diagnostic capture of the cycle in progress (Issue #1727); `null` when the capture is off. */
	@Volatile
	private var cycleCapture: PromptCapture.CycleCapture? = null

	/** The emergency-queue mark of the cycle in progress ([acceptedLlmEmergencyPosts] at its start; Issue #1484). */
	@Volatile
	private var emergencyPostMark: Long = 0L

	/** How many `LLM` posts the emergency queue has accepted so far; 0 without a queue. */
	private fun acceptedLlmEmergencyPosts(): Long =
		(emergencyQueue ?: emergencyQueueSource())?.acceptedPostsBy(ActionAuthor.LLM) ?: 0L

	/** Whether a tool of the cycle in progress posted an emergency command the queue accepted (Issue #1484). */
	private fun postedEmergencyThisCycle(): Boolean = acceptedLlmEmergencyPosts() > emergencyPostMark

	/**
	 * This cycle's V2 tool calls as the model made them (Issue #1588), for the cycle history: the cycle's commands, then
	 * its emergency posts (KTL B2), which are outside the per-cycle cap.
	 */
	private fun v2CallsThisCycle(): List<String> =
		(sinkHolder.emittedCommandsThisCycle() + sinkHolder.emergenciesThisCycle()).mapNotNull(CommandOutcomeText::callOf)

	/**
	 * The emitted actions the skipped NEXT SECTION offers are counted from (Issue #1588): a V2 `set_route` acts on
	 * its train's offer as a V1 `request_route` does, so it stands in as one, with no origin.
	 */
	private fun emittedForOfferCount(): List<DispatchAction> =
		sinkHolder.emittedActionsThisCycle() +
			sinkHolder.emittedCommandsThisCycle().filterIsInstance<HighLevelCommand.SetRoute>().map {
				DispatchAction.RequestRoute(it.train, fromEndpointName = "", toEndpointName = it.target)
			}

	/**
	 * Classifies an acting cycle from its emissions: [TickOutcome.LLM_ACTIONS], or
	 * [TickOutcome.LLM_NO_OP] when every emission this cycle was an explicit `no_op` and the cycle posted no
	 * emergency command (Issue #834, required change 2; review of #1639 row b). Shared by the success path ([handleSuccess]) and the failure path
	 * ([recordFailureAndEndCycle]) since the #1058 review round, so the two classify identically.
	 *
	 * An empty emission list classifies as [TickOutcome.LLM_ACTIONS]: [handleSuccess] also calls
	 * this for a cycle that returned decisions directly (the defensive `decisions.isNotEmpty()`
	 * disjunct), where "no no_op among zero emissions" means the actions came back as the return
	 * value — the action case.
	 */
	private fun outcomeFromEmissions(): TickOutcome {
		val emitted = sinkHolder.emittedActionsThisCycle()
		// Issue #1588: a V2 command is an action, so a cycle with one is no no_op cycle. So is an emergency the
		// cycle posted (review of #1639 row b), which is outside the batch and the cap, also next to a no_op.
		val v2Actions =
			sinkHolder.emittedCommandsThisCycle().any { it !is HighLevelCommand.NoOp } ||
				sinkHolder.emergenciesThisCycle().isNotEmpty() ||
				postedEmergencyThisCycle()
		return if (!v2Actions && emitted.isNotEmpty() && emitted.all { it is DispatchAction.NoOp }) {
			TickOutcome.LLM_NO_OP
		} else {
			TickOutcome.LLM_ACTIONS
		}
	}

	/**
	 * Logs one circuit-breaker skip (Issue #1058): `warn` once per open window (tracked via
	 * [LlmCircuitBreaker.openCount] against [lastWarnedOpenCount]), `debug` for every further skip
	 * in that same window — so a sustained outage never floods the log with one line per tick.
	 */
	private fun logBreakerSkip(simTime: Double) {
		val openCount = circuitBreaker.openCount
		if (openCount != lastWarnedOpenCount) {
			lastWarnedOpenCount = openCount
			logger.warn {
				"KoogAgentPlanAdapter: circuit breaker OPEN after repeated LLM failures — skipping " +
					"the LLM call, the cycles are silent until it probes recovery " +
					"(simTime=$simTime, consecutiveFailures=${circuitBreaker.consecutiveFailures})"
			}
		} else {
			logger.debug {
				"KoogAgentPlanAdapter: circuit breaker still OPEN — skipping the LLM call " +
					"(simTime=$simTime)"
			}
		}
	}

	/**
	 * `true` when [observation] describes an idle station: no approved (active) trains and no
	 * unapproved (queued) trains — there is genuinely nothing for a dispatcher to do this cycle.
	 *
	 * Deliberately narrow (Issue #834): defined *only* as
	 * `approvedTrainCount == 0 && unapprovedTrains.isEmpty()`, not the wider "no action was
	 * applicable" (e.g. every queued train blocked, every reservation already extended). The
	 * wider variant was considered and rejected during planning — it would fold genuine LLM
	 * failures on a busy station into the same success bucket as this narrow, unambiguous case.
	 *
	 * **Guards against [SimulationSnapshot.EMPTY]** — the pre-first-capture sentinel returned by
	 * [cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort.snapshot] before the first on-thread
	 * `captureSnapshot()` call. It carries no train positions and therefore looks idle by the
	 * predicate above without being a real idle tick, so a cycle observing it is an empty plan,
	 * never an idle no-op. Checked by reference identity (`!==`) against the singleton,
	 * which is both the cheapest possible check and the only one that cannot misclassify a
	 * genuinely idle *real* snapshot (structural equality would also match a real snapshot whose
	 * fields all happen to equal [SimulationSnapshot.EMPTY]'s defaults, e.g. `simTime == 0.0`
	 * with zero trains at the very start of a run).
	 */
	private fun isIdleStation(observation: DispatchObservation): Boolean =
		observation.snapshot !== SimulationSnapshot.EMPTY &&
			observation.approvedTrainCount == 0 &&
			observation.unapprovedTrains.isEmpty()

	/**
	 * Whether the observation proves that every active train is moving with a reserved path ahead
	 * and no train is waiting for approval, so a silent LLM cycle left nothing undone (Issue #988).
	 *
	 * All of the following must hold, otherwise the cycle is an empty plan (Issue #1413):
	 * - the snapshot is not the [SimulationSnapshot.EMPTY] placeholder (checked by reference, see
	 *   [isIdleStation]);
	 * - [DispatchObservation.unapprovedTrains] is empty — a queued train waits for an admission;
	 * - there is at least one train position;
	 * - for every train position a perception exists, its `velocity` is above zero and its
	 *   `signalAheadName` is non-null (null means no path is reserved ahead). A missing
	 *   perception means "not proven";
	 * - no block input (inner or outer) is owed a path extension ([needsPathExtension]): a moving
	 *   train with a signal ahead may still be owed a route extension, and without it the train
	 *   brakes to a stop.
	 *
	 * The signal aspect is deliberately not part of the predicate: it cannot say whether a
	 * dispatcher action is owed. A pending route extension, checked through the block inputs,
	 * is what blocks this branch.
	 */
	private fun allTrainsMovingWithPathAhead(observation: DispatchObservation): Boolean {
		val snapshot = observation.snapshot
		return snapshot !== SimulationSnapshot.EMPTY &&
			observation.unapprovedTrains.isEmpty() &&
			snapshot.trainPositions.isNotEmpty() &&
			snapshot.trainPositions.all { position ->
				val perception = snapshot.trainPerception(position.trainId)
				perception != null && perception.velocity > 0.0 && perception.signalAheadName != null
			} &&
			observation.innerBlockInputs.none { needsPathExtension(it) } &&
			observation.outerBlockInputs.none { needsPathExtension(it) }
	}

	/**
	 * Whether [input] is owed a forward path — an observation fact over the input's own state, read
	 * the way the rule-based arm reads it (it does not model the same-tick separator claim, a
	 * missing next separator, or the Issue #1244 guard that skips an awaiting input whose pick is
	 * the end of the route it already holds, so it may say `true` where a dispatcher would defer,
	 * which only turns an all-moving cycle into an empty plan and is therefore safe):
	 * - OCCUPIED: the train approaches this input and either the path is not yet extended beyond it
	 *   or the route extension is awaited;
	 * - RESERVED: a path is set up toward this input and is not yet extended beyond it;
	 * - FREE: never.
	 *
	 * `NextHopResolver` does apply the same held-end guard, so the model is not offered that hop
	 * either.
	 */
	private fun needsPathExtension(input: BlockInputObservation): Boolean =
		when (input.state) {
			TrackFacility.State.FREE -> {
				false
			}

			TrackFacility.State.OCCUPIED -> {
				input.isApproachingThisInput && (!input.pathAlreadyExtendedBeyond || input.awaitingRouteExtension)
			}

			TrackFacility.State.RESERVED -> {
				input.pathSetUpTowardThisInput && !input.pathAlreadyExtendedBeyond
			}
		}

	/**
	 * Publishes one completed cycle to the tick listener, to [cycleHistory] and to its
	 * [CycleHistory.skippedTrainsNote].
	 *
	 * A single funnel rather than a call pair at each cycle ending: the history, the note and
	 * the tick taxonomy must never disagree about how a cycle ended, and they cannot drift if
	 * there is only one place that reports all three.
	 *
	 * The recorded actions are read from [sinkHolder], so they are what the **agent** emitted.
	 *
	 * @param latencyMs Cycle latency measured by [plan] (see its "Latency measurement" KDoc), or
	 *   `null` when this cycle never reached the measured window. Forwarded to
	 *   [TickRecord.latencyMs]; not part of [cycleHistory] (the model's own memory does not need
	 *   its own timing).
	 * @param countOffersFrom The cycle's own observation when the model was shown a cycle message
	 *   (every ending except an agent-creation failure and a breaker skip): this method counts
	 *   [TickRecord.nextSectionOffers] from it (Issue #1302, see [countNextSectionOffers]) and hands
	 *   the skipped trains to the skipped-trains note (Issue #1413). `null` — no message was shown —
	 *   counts nothing, reports a plain not-measured `null` count and leaves the note's trains as
	 *   they are; the parameter carries the signal, so behaviour is never keyed on [outcome].
	 * @param timeoutNoOpCause Forwarded to [TickRecord.timeoutNoOpCause]; set exactly when [outcome]
	 *   is [TickOutcome.TIMEOUT_NOOP].
	 * @param failedAfterEmissionCause Forwarded to [TickRecord.failedAfterEmissionCause]: the cause of a
	 *   failure after a partial emission (Issue #1714), `null` on every other ending.
	 */
	private fun reportTick(
		outcome: TickOutcome,
		simTime: Double,
		latencyMs: Long?,
		countOffersFrom: DispatchObservation? = null,
		timeoutNoOpCause: TimeoutNoOpCause? = null,
		generationCut: Boolean = false,
		failedAfterEmissionCause: SilentCycleCause? = null
	) {
		// Issue #1637: a train the cycle message left out was offered no NEXT SECTION.
		val shownFrom = countOffersFrom?.withoutActiveTrains(cyclePromptCuts?.hiddenActiveTrainIds.orEmpty())
		val (nextSectionOffers, nextSectionOffersFailed) = countNextSectionOffers(shownFrom)
		tickListeners.onTick(
			TickRecord(
				outcome,
				simTime,
				timeoutNoOpCause = timeoutNoOpCause,
				latencyMs = latencyMs,
				nextSectionOffers = nextSectionOffers,
				nextSectionOffersFailed = nextSectionOffersFailed,
				generationCut = generationCut,
				ollamaReplies = cycleReplies?.replyFacts ?: emptyList(),
				llmRenewals = sinkHolder.renewalsThisCycle(),
				actionLimitRefused = sinkHolder.capRefusedThisCycle(),
				promptCuts = cyclePromptCuts?.cutParts.orEmpty(),
				failedAfterEmissionCause = failedAfterEmissionCause
			)
		)
		cycleHistory.record(simTime, outcome, sinkHolder.emittedActionsThisCycle(), v2CallsThisCycle())
		// Issue #1413: a count that failed still showed a message, so it names no train rather than stale ones.
		val skippedTrainIds =
			countOffersFrom?.let { nextSectionOffers?.skippedTrainIds ?: emptySet() }
		cycleHistory.skippedTrainsNote.recordCycle(skippedTrainIds, silent = SilentCycleCause.isSilent(outcome))
		// Issue #1624: the dock's last silent cycle, with k = the trains the note names after this cycle.
		val silentCause = SilentCycleCause.of(outcome, timeoutNoOpCause)
		cycleCapture?.finish(silentCause)
		cycleCapture = null
		silentCause?.let { cause ->
			cycleHistory.silentCycleBoard.publish(
				LastSilentCycle(cause, simTime, cycleHistory.skippedTrainsNote.trainCount)
			)
		}
		// Issue #1626: the dock's "LLM unreachable since T" line.
		cycleHistory.reachabilityBoard.onCycle(silentCause, simTime, gotReply = (cycleReplies?.replyCount ?: 0) > 0)
	}

	/**
	 * Counts the NEXT SECTION hops [observation]'s cycle message offered and the LLM left without an
	 * accepted `request_route` (Issue #1302, step 1 "record" of #992 F8) — see
	 * [NextSectionOfferCount] for what "accepted" means. A `null` [observation] — a cycle that showed
	 * the model no message — yields the plain not-measured `null to false` pair without invoking
	 * the counter.
	 *
	 * Called only by [reportTick]. The count feeds no decision and no emission; since Issue #1413
	 * its skipped trains feed the skipped-trains note of the next cycle message.
	 *
	 * Two endings worth knowing:
	 * - [TickOutcome.LLM_SILENT_ALL_MOVING] is always (0, 0) by construction: the branch is taken only
	 *   when no block input [needsPathExtension], and that predicate is a superset of
	 *   `ReservationTargetPolicy.eligibleTarget` (Issue #1461), so no hop is offered. It is computed
	 *   anyway, so a drift between the two predicates would show up as a non-zero count.
	 * - On the defensive `decisions.isNotEmpty()` arm of [handleSuccess] (dead today, see
	 *   [reportActedCycle]) the returned decisions are not in [SinkHolder.emittedActionsThisCycle],
	 *   so their trains would count as skipped.
	 *
	 * Never throws: an exception out of [plan] would kill the driver thread for the rest of the run,
	 * so a failing count logs WARN and its cycle reports [TickRecord.nextSectionOffersFailed] — the
	 * count is *failed* and [DefaultDispatcherRunRecorder] publishes the run's whole offer group
	 * absent over it; never a measured `0` (PR #1408 review round).
	 *
	 * @return [reportTick]'s nextSectionOffers paired with whether the counter was invoked and
	 *   threw — the TickRecord.nextSectionOffersFailed flag (PR #1408 review round). Internal
	 *   plumbing only; this pair never leaves the adapter.
	 */
	private fun countNextSectionOffers(observation: DispatchObservation?): Pair<NextSectionOfferCount?, Boolean> =
		when (observation) {
			null -> {
				null to false
			}

			else -> {
				try {
					nextSectionOfferCounter.count(observation, emittedForOfferCount()) to false
				} catch (e: Exception) {
					logger.warn(e) {
						"KoogAgentPlanAdapter: counting the skipped NEXT SECTION offers failed — recording the " +
							"count as failed (simTime=${observation.snapshot.simTime})"
					}
					null to true
				}
			}
		}

	/**
	 * Returns the cached [KoogDispatchAgent], creating it lazily on the first call.
	 *
	 * Thread-safe: a [Mutex] serializes concurrent initializations so exactly one
	 * [KoogAgentFactory.createAgent] call is made even when [plan] is invoked from
	 * multiple coroutines simultaneously. The `@Volatile` fast-path check avoids lock
	 * contention after initialization. [releaseAgent] takes the same [agentInitMutex]
	 * (#1096 review round), so a release can never observe a half-published create and
	 * miss the fresh agent — it either runs before this call starts or blocks until this
	 * call (and its mutex hold) finishes, never in between.
	 */
	private suspend fun getOrCreateAgent(): KoogDispatchAgent {
		agent?.let { return it }
		return agentInitMutex.withLock {
			agent ?: agentFactory.createAgent(context).also { agent = it }
		}
	}

	/**
	 * Drop and close the cached Koog agent so its workers do not outlive the run (Issue #1072).
	 *
	 * Idempotent. The next [plan] call recreates the agent via [getOrCreateAgent]. Non-suspend
	 * on purpose — callers are the GUI's background release thread, headless main, and
	 * [MeasuringPlanAdapter.releaseAgent] — so this bridges to suspend with `runBlocking`; that
	 * is safe because none of those callers are already inside a coroutine holding
	 * [agentInitMutex]. Taking the same mutex [getOrCreateAgent] uses (#1096 review round) makes
	 * the earlier create-vs-release race (finding 2: a release could observe no cached agent
	 * while a create was in flight, and the freshly published agent would then leak) impossible
	 * by construction — the two paths simply cannot interleave. Close runs after the mutex is
	 * released so a slow or hanging close does not block the next cycle's create.
	 *
	 * Does **not** close the shared [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor].
	 */
	fun releaseAgent() {
		runBlocking {
			val previous = agentInitMutex.withLock { agent.also { agent = null } }
			if (previous != null) {
				logger.debug { "Releasing cached Koog dispatch agent at end of run" }
				previous.close()
			}
		}
	}
}
