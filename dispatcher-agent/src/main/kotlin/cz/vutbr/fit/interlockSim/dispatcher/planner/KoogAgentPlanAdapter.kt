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
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Duration
import kotlin.time.TimeSource

/**
 * [DispatcherPlanner] backed by the Koog LLM agent with a deterministic [Dispatcher] fallback.
 *
 * Runs the DISPATCHER agent against a local Ollama model (via [KoogAgentFactory]) and falls back
 * to the deterministic [fallbackDispatcher] (typically [cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher])
 * whenever the LLM:
 * - stalls (exceeds [inferenceTimeout])
 * - returns an empty decision list (agent found nothing to do or skeleton not yet implemented)
 * - throws any exception (network error, invalid tool call, etc.)
 *
 * ## Design
 *
 * - **Async**: [capabilities.isAsynchronous] is `true`; the Koog agent may suspend during
 *   LLM inference. This requires a pacing [cz.vutbr.fit.interlockSim.context.SimulationController]
 *   (e.g. [cz.vutbr.fit.interlockSim.dispatcher.DelegatingSimulationController]) — use with
 *   GUI-based examples only ([assertPlannerPacingCompatible] enforces this at startup).
 * - **Timeout guard**: [withTimeout] wraps each [KoogDispatchAgent.decideAsync] call with
 *   [inferenceTimeout]. On timeout, the fallback dispatcher takes over for that cycle.
 * - **Lazy agent creation with warm-up**: the Koog agent is created on the first [plan]
 *   invocation via [KoogAgentFactory.createAgent] (a `suspend` function). As part of agent
 *   creation, [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelPrewarmer.warmUp]
 *   fires a minimal request to preload the configured model into Ollama memory — this happens
 *   *before* [withTimeout] starts, so cold model-load latency is absorbed here rather than
 *   inside the per-cycle timeout budget.
 *
 * ## Overload handling (Issue #1058)
 *
 * - **Circuit breaker**: [circuitBreaker] tracks consecutive cycle failures (timeout or exception,
 *   after any retry — see below). Once [LlmCircuitBreaker.recordFailure] accumulates
 *   `failureThreshold` failures in a row, the breaker OPENs and [plan] skips the LLM call entirely
 *   for a cooldown window of simulation time, going straight to [fallbackDispatcher] — so sustained
 *   LLM slowness stops paying a full [inferenceTimeout] stall on every tick. After the cooldown, a
 *   single HALF_OPEN probe cycle is attempted; success closes the breaker, failure re-opens it.
 *   The breaker grants exactly one in-flight probe at a time (see [LlmCircuitBreaker]'s
 *   "Single-probe guard"), and [plan] releases the claim in a `try/finally` so a cancelled probe
 *   cannot wedge the breaker in HALF_OPEN.
 * - **One bounded retry**: a plain (non-timeout) exception from `decideAsync` is retried exactly
 *   once within the same cycle before the fallback is consulted — a timeout is never retried
 *   (retrying it would double the 30s stall, the opposite of what an overloaded system needs), and
 *   neither is a failed attempt that already emitted actuator actions (the emissions are posted;
 *   a retry could double-dispatch a second action for the same train). Only the cycle's final
 *   outcome (not each attempt) is reported to [circuitBreaker].
 * - **Log hygiene**: repeated skips while the breaker is OPEN log at `warn` once per open window and
 *   at `debug` afterwards — never a stack trace per tick.
 *
 * ## Fallback priority
 *
 * 1. LLM cycle completes **and the LLM acted via its actuator tools** this cycle (detected by
 *    the [sinkHolder] per-cycle emission counter — see the "How the LLM acted via tools is
 *    detected" section; actuator tools emit their [DispatchAction]s to the shared [sinkHolder],
 *    whose queue-posting wrapper converts them to [cz.vutbr.fit.interlockSim.sim.DispatchDecision]s
 *    and posts them to [commandQueue] as a side effect) → use the result as-is, never fall back.
 *    An empty returned list with tool side effects is the *normal, successful* outcome once real
 *    Koog tool-calling is wired: a completed cycle whose `decideAsync` returns empty (it always
 *    does — see [KoogDispatchAgentImpl]) does not mean the LLM did nothing. Treating that case
 *    as failure and invoking [fallbackDispatcher] on top would double-dispatch: the LLM's
 *    tool-driven decision plus the rule engine's independently-decided one for the same train/hop,
 *    posted to the same queue in the same drain cycle — risking the duplicate-`ReservePath`
 *    train-freeze regression `DispatchDecisionApplier`'s own KDoc documents as a past incident,
 *    from a new source. A deliberately emitted `no_op` also counts as "acted" (the LLM chose to
 *    do nothing), so the fallback does not run on top of an explicit no-op either — but is
 *    reported as [TickOutcome.LLM_NO_OP] rather than [TickOutcome.LLM_ACTIONS] when *every*
 *    emission this cycle was `no_op` (Issue #834, required change 2): a no-op tick is not an
 *    action tick even though both skip the fallback for the same double-dispatch reason.
 *    **A failed cycle with a partial emission gets the same protection** (#1058 review round):
 *    the posted emissions are kept, no retry runs, the failure still feeds [circuitBreaker], and
 *    the tick is reported through the emission classification rather than [TickOutcome.RULE_FALLBACK].
 *    Because the guard covers the whole cycle, an offered NEXT SECTION hop the LLM did not request
 *    waits for a later cycle; these endings (and [TickOutcome.LLM_SILENT_ALL_MOVING]) count such
 *    skipped offers on [TickRecord.nextSectionOffers] — reporting only (Issue #1302).
 * 2. LLM cycle completes, invoked no actuator tool, and the station is **idle** — no approved
 *    (active) trains and no unapproved (queued) trains (Issue #834) → do NOT fall back; report
 *    [TickOutcome.LLM_NO_OP]. There is nothing to dispatch, so a correctly-idle LLM cycle must not
 *    be scored as a rule-based-fallback run failure (the defect Issue #834 reports:
 *    `fallback: reason=EMPTY_NO_TOOLS ... ollamaSuccessRate=27%` on an empty station). See
 *    [isIdleStation] for the exact predicate and its [SimulationSnapshot.EMPTY] guard.
 * 3. LLM cycle completes, invoked no actuator tool, and the station is **not idle** (an active or
 *    queued train the LLM left unaddressed) — the LLM produced nothing this cycle → consult
 *    [fallbackDispatcher] either way (Issue #927): nothing was posted this cycle, so there is no
 *    double-dispatch risk, and because the LLM is stateless across cycles (a fresh
 *    `singleRunStrategy()` execution per [KoogDispatchAgent.decideAsync] — the agent itself is
 *    cached and reused; see [KoogAgentFactory]), a silent cycle is not a preamble to a later
 *    routing cycle — not consulting the fallback would leave queued trains never routed, stalled
 *    at their entry signal indefinitely. If the fallback finds and dispatches something, that is
 *    a genuine miss, reported as [TickOutcome.RULE_FALLBACK]; if it too finds nothing legal to
 *    do, the tick was never actionable, reported as [TickOutcome.LLM_SILENT_NONACTIONABLE] —
 *    see [runFallback]'s "Outcome classification" KDoc.
 *    **Exception (Issue #988):** when the silent cycle is observed with every active train moving
 *    and holding a reserved path ahead, and no train is queued (see [allTrainsMovingWithPathAhead]),
 *    nothing needed dispatching — the fallback is **not** consulted and the tick is reported as
 *    [TickOutcome.LLM_SILENT_ALL_MOVING], an LLM success.
 * 4. LLM times out → fall back to [fallbackDispatcher]
 * 5. LLM throws exception → fall back to [fallbackDispatcher] (re-throws [CancellationException])
 *
 * ## A generation cut by `num_predict` acts on nothing (Issue #1342)
 *
 * Checked after every attempt, before the retry and before [handleSuccess]: when any `/api/chat`
 * reply of the cycle ended with `done_reason == "length"` (read by
 * [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaReplyObserver] into the cycle's
 * [OllamaCycleReplies]), the cycle is never retried (a retry doubles the stall), the circuit
 * breaker records a failure, and the rule-based fallback is not consulted. Without an emission the
 * tick is [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.THINKING_TRUNCATED]; with one, the
 * emissions stand and classify the tick, as for any partial emission. This is R7 of Goal 9B for this
 * one cause: queued trains wait at their entry signal and moving trains keep their reserved paths.
 * After [LlmCircuitBreaker]'s threshold of consecutive cuts the breaker opens and its skip falls
 * back as today — the stall bound of this ending until the R7 watchdog exists.
 *
 * **A cut reply's own payload acts on nothing.** Ollama's default branch can deliver a
 * `done_reason == "length"` reply that still carries a complete actuator tool call, and Koog's tool
 * loop would execute it inside [attemptInference] — the cap stops that generation before the model
 * finished reasoning, so its calls must not reach the queue. The actuator tools' emission funnel
 * (`agents.tools.emitOrRejectForCap` and `NoOpTool`) therefore refuses a call while
 * [OllamaCycleReplies.lastReplyCut] holds (the reply whose payload is on stage was cut), sealing
 * the cut reply's payload at the emission. A decision the model made in a *complete* reply of the
 * same cycle — before the cut reply or after the cut reply's calls were refused — was fully
 * generated and still stands: sealing those would turn a cut ending into no-act-and-fall-back and
 * double-dispatch. The refusal carries no rejection code (a cut is a generation fault, not an
 * argument error) and the loop may still send the refusal back as tool traffic under the pinned
 * Koog 1.1.1; the breaker failure below bounds that overhead.
 *
 * ## Fallback decision input (Issue #1343)
 *
 * The fallback always decides on ONE whole observation, never on fields of one combined with
 * fields of another. Which one depends on how long the simulation ran since the cycle's own
 * observation was taken:
 *
 * | Fallback cause | Decides on | Why |
 * |---|---|---|
 * | timeout (4) | latest published state | the simulation ran for the whole inference window |
 * | exception (5) | latest published state | the same, for as long as the attempt(s) ran |
 * | agent-creation failure | latest published state | `OllamaModelPrewarmer.warmUp` can take seconds on a cold model |
 * | circuit-breaker skip | the cycle's own observation | no delay: no LLM call is made |
 * | silent cycle on a non-idle station (3) | the cycle's own observation | judged on the state the LLM was shown |
 * | failure after a partial emission | nothing (no fallback runs) | the emitted actions stand |
 *
 * "Latest published state" is what [latestObservationReader] returns when it is at least as new as
 * the cycle's own observation; otherwise (no reader, nothing published yet, an older state) the
 * cycle's own observation is used whole — see [latestObservationOr]. The read never requests or
 * awaits a sim-thread capture (constraint C3, see [LatestObservationReader]). The reported tick and
 * the circuit breaker keep the cycle's own sim time: they account for this cycle, which started
 * then.
 *
 * ## How "the LLM acted via tools" is detected
 *
 * [SinkHolder.resetCycleEmissionCount] is called at the top of [plan] — before every early exit
 * and before [KoogDispatchAgent.decideAsync] — and [SinkHolder.actedThisCycle] immediately after
 * the attempt. The counter is incremented by each actuator-tool [SinkHolder.emit] during the
 * LLM's tool-calling loop. This
 * counts [SinkHolder.emit] **calls**, not queue **contents**, so it is immune to the kDisco sim
 * thread draining the queue between the two samples — the false-negative window that an
 * [ActuatorCommandQueue.approximateSize] before/after delta could not close under the production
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
 * **Residual safety** (the backstop if a detection miss ever did occur, e.g. a tool post
 * rejected by queue backpressure so no call is counted): the downstream layers are idempotent —
 * `ShuntingLoop.approveQueuedTrain` is a no-op for an already-active/nonexistent train, and the
 * reservation layer's block-exclusivity rejects a duplicate `ReservePath` for an already-owned
 * block (`AllPathsBlocked`). So a fallback firing on top of an already-acted cycle degrades to a
 * redundant (rejected) decision rather than a corrupting one. The call counter exists to avoid
 * relying on that backstop in the common case.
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
 * @param fallbackDispatcher Deterministic rule-based fallback invoked when the LLM cannot
 *                       produce valid decisions (typically [cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher]).
 *                       Readable so wiring tests can pin its admission cap (Issue #1303).
 * @param inferenceTimeout Maximum wall-clock time to wait for a single LLM response before
 *                       invoking the fallback. Defaults to 30 seconds (matches
 *                       [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig.DEFAULT_INFERENCE_TIMEOUT]).
 * @param commandQueue   Shared actuator command queue for this context. Used by this adapter to
 *                       advance the correlation cycle before each LLM inference call via
 *                       [ActuatorCommandQueue.advanceCorrelationCycle].
 * @param sinkHolder     Per-context [SinkHolder] shared with [KoogAgentFactory]. The factory
 *                       installs the queue-posting wrapper on its `current`; this adapter reads
 *                       its per-cycle emission counter to detect whether the LLM acted via tools
 *                       (see the "How the LLM acted via tools is detected" section).
 * @param cycleHistory   Bounded history of previous cycles, rendered into the next cycle's
 *                       prompt by the agent. Defaults to a disabled history, reproducing the
 *                       previous stateless-per-cycle behaviour.
 * @param circuitBreaker Guards against sustained LLM overload — see "Overload handling" above.
 *                       Defaults to a fresh breaker with the class default threshold/cooldown.
 * @param nextSectionOfferCounter Counts the NEXT SECTION offers a fallback-skipping cycle left
 *                       unrequested, for [TickRecord.nextSectionOffers] only (Issue #1302 — see
 *                       [countNextSectionOffers]). Defaults to [NextSectionOfferCounter.LIVE].
 * @param emergencyQueue The arm's emergency queue (Issue #1484): a cycle that hit its deadline, failed or was cut
 *                       after its tool posted an emergency command there is not handed to the fallback (see
 *                       "An emergency post is the cycle's act"). `null`: no emergency channel, nothing changes.
 *
 * ## An emergency post is the cycle's act (Issue #1484; traffic-simulation-expert ruling on `TIMEOUT_WITH_EMERGENCY`)
 *
 * A restricting command a tool of the cycle posted to the emergency channel ([emergencyQueue], through
 * `EmergencyPoster`) is an emission of the cycle, like a posted actuator action. On the three inference endings that
 * would otherwise run the fallback or report nothing (timeout, exception, a `num_predict` cut), one guard,
 * `actedThisCycle() || emergency posts of this cycle > 0`, keeps the posted commands and suppresses retry and
 * fallback: the emergency command commits at its D with author `LLM`, and the rule engine does not act on top of it.
 * A timeout or a cut with such a post is [TickOutcome.TIMEOUT_WITH_EMERGENCY] (a cut also `generationCut`); an
 * exception keeps [outcomeFromEmissions]. The cycle's posts are counted as the queue's accepted `LLM` posts since a mark
 * taken after [ActuatorCommandQueue.advanceCorrelationCycle] at the cycle's start: `EMERGENCY_SYSTEM` posts, posts of an
 * earlier cycle and a post the MANUAL gate dropped before the queue never count; a post refused later at D still does.
 * Not on the agent-creation failure or the circuit-breaker skip: no inference ran there. No V1 tool posts yet (SP11).
 *
 * Known gap, not fixed here: in a *later* cycle that times out with no post, the fallback still runs (C8), and its
 * `SetRoute` from an emergency-stopped signal lifts that signal's latch (ruling E7 allows any author the mode admits).
 * It is a counted, non-clean act on a fresh observation; #1413 removes that fallback.
 */
class KoogAgentPlanAdapter(
	private val agentFactory: KoogAgentFactory,
	private val context: DefaultSimulationContext,
	val fallbackDispatcher: Dispatcher,
	private val inferenceTimeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
	private val commandQueue: ActuatorCommandQueue,
	private val sinkHolder: SinkHolder,
	private val cycleHistory: CycleHistory = CycleHistory(capacity = 0),
	val circuitBreaker: LlmCircuitBreaker = LlmCircuitBreaker(),
	private val nextSectionOfferCounter: NextSectionOfferCounter = NextSectionOfferCounter.LIVE,
	private val emergencyQueue: EmergencyCommandQueue? = null
) : DispatcherPlanner {
	companion object {
		private val logger = KotlinLogging.logger {}

		/** Human-readable name identifying this planner. */
		const val PLANNER_NAME = "KoogAgent+RuleBasedFallback"

		/** Default inference timeout in seconds — matches OllamaExecutorConfig.DEFAULT_INFERENCE_TIMEOUT. */
		const val DEFAULT_TIMEOUT_SECONDS: Long = 30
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

	/**
	 * Source of the latest published state for the fallback after a failed cycle (Issue #1343).
	 *
	 * When a cycle times out, throws, or fails to create its agent, the simulation has kept running
	 * meanwhile — up to [inferenceTimeout] for an inference, longer with the retry, seconds for a
	 * cold model warm-up — so the cycle's own observation is that much out of date. On 2026-11-01
	 * the fallback asked `zB → doA1` for a train that had already left `kB`, and the interlocking
	 * refused it as a non-contiguous origin. Those fallbacks therefore decide on the observation
	 * this reader returns instead — see the class KDoc's "Fallback decision input" table for every
	 * cause.
	 *
	 * Installed after construction by the [cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver]
	 * this adapter is handed to as `plannerTickSource`, over the driver's own sensor port
	 * ([LatestObservationReader.fromPorts]); a property rather than a constructor parameter, like
	 * [addTickListener], so the constructor stays as it is. `null` (the default, e.g. for an
	 * adapter no driver drives) keeps the pre-#1343 behaviour: the fallback decides on the cycle's
	 * own observation.
	 */
	@Volatile
	var latestObservationReader: LatestObservationReader? = null

	/** Outcome of one attempt at [KoogDispatchAgent.decideAsync], wrapped for [attemptInference]'s callers. */
	private sealed class InferenceAttempt {
		abstract val latencyMs: Long

		data class Success(
			val decisions: List<DispatchDecision>,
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
	 * decides whether to retry, fall back, or feed the [circuitBreaker]. A [CancellationException]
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
				withContext(replies) {
					withTimeout(inferenceTimeout.toMillis()) { agent.decideAsync(observation) }
				}
			InferenceAttempt.Success(decisions, mark.elapsedNow().inWholeMilliseconds)
		} catch (e: TimeoutCancellationException) {
			InferenceAttempt.TimedOut(mark.elapsedNow().inWholeMilliseconds)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			InferenceAttempt.Failed(e, mark.elapsedNow().inWholeMilliseconds)
		}

	/**
	 * Produces dispatch decisions by consulting the Koog LLM agent, falling back to
	 * [fallbackDispatcher] on an empty result on a non-idle station, on timeout, or on any
	 * exception. An empty result on an *idle* station (no active or queued trains, per
	 * [isIdleStation]) is a correct no-op, not a fallback trigger — see "Fallback priority" above
	 * (Issue #834).
	 *
	 * The fallback is invoked transparently — callers observe valid decisions regardless
	 * of which path (LLM or rule-based) produced them.
	 *
	 * ## Latency measurement (Issue #834, SP2c.11)
	 *
	 * Every listener registered via [addTickListener] receives a latency figure via
	 * [TickRecord.latencyMs], measured with a monotonic clock ([TimeSource.Monotonic]) around the
	 * `withTimeout { a.decideAsync(observation) }` call only — deliberately **not** the whole
	 * `plan()` attempt. Including [getOrCreateAgent] would fold the one-time
	 * `OllamaModelPrewarmer.warmUp` cost into the very first cycle's sample, making it a durable
	 * outlier that skews every run's p95. The mark is taken right before `withTimeout` starts (the
	 * cheap `commandQueue`/`sinkHolder` bookkeeping calls before it are negligible next to an LLM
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
	 * @return Non-null list of decisions; may be the rule-based fallback result.
	 */
	override suspend fun plan(observation: DispatchObservation): List<DispatchDecision> {
		// Zero the per-cycle emission counter at the start of EVERY cycle — LLM attempt, breaker
		// skip, or agent-creation failure — so actedThisCycle()/emittedActionsThisCycle() reflect
		// only this cycle (#1058 review round). Without this, a cycle cancelled mid-inference
		// leaves its partial emissions behind and the NEXT cycle's early exits would report the
		// previous cycle's actions as their own.
		sinkHolder.resetCycleEmissionCount()
		// Agent creation gets its own narrow try/catch, deliberately NOT wrapping the rest of this
		// cycle: createAgent runs OllamaModelPrewarmer.warmUp — real network I/O that can fail —
		// and if that call sat outside a try its exception would escape plan() altogether,
		// propagating out of AgentLoopDriver.runCycle() into a daemon thread with no
		// uncaught-exception handler and killing the dispatcher for the rest of the run. A creation
		// failure is an ordinary counted fallback like any other LLM failure, and `agent` stays
		// null so the next cycle retries rather than the whole run being demoted to rule-based by
		// one transient fault.
		//
		// Issue #999: a tick-listener throw can no longer reach any catch in this method —
		// [CompositeTickListener] isolates every delegate — so this try/catch only ever sees
		// agent-creation failures. Widening it to cover the rest of the cycle would still be
		// wrong: a fallback whose own `decide()` throws (see "exception fallback that also throws
		// still records the tick before propagating") would be caught here too and produce a
		// second, spurious fallback attempt.
		val a =
			try {
				getOrCreateAgent()
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				// Issue #1343 (TSE ruling on PR #1353): a cold warm-up can take seconds while the
				// simulation runs, so this fallback decides on the latest published state too.
				return runFallback(
					observation = observation,
					latencyMs = null,
					outcomeFromFallbackOracle = false,
					decisionInput = { latestObservationOr(observation) }
				) {
					logger.warn(e) {
						"KoogAgentPlanAdapter: LLM call failed — applying rule-based fallback " +
							"(simTime=${observation.snapshot.simTime})"
					}
				}
			}

		if (!circuitBreaker.shouldAttempt(observation.snapshot.simTime)) {
			// Sustained overload (Issue #1058): the breaker is OPEN and the cooldown has not
			// elapsed yet. Skip the LLM call entirely — no withTimeout stall — but still advance
			// the correlation cycle so AgentLoopDriver's postAll and Sp2c21MetricsRecorder's
			// tickIndex stay aligned across consecutive OPEN-window skips (#1073 review round).
			// latencyMs is null: no inference was attempted this cycle, exactly like the
			// getOrCreateAgent-failure case.
			commandQueue.advanceCorrelationCycle()
			return runFallback(
				observation = observation,
				latencyMs = null,
				outcomeFromFallbackOracle = false
			) {
				logBreakerSkip(observation.snapshot.simTime)
			}
		}

		// Advance the correlation-map cycle counter before the LLM cycle so every decision
		// posted by actuator tools during decideAsync receives the correct tick index.
		commandQueue.advanceCorrelationCycle()
		// Issue #1484: the mark of the cycle's emergency posts, taken at its start (see "An emergency post is the
		// cycle's act").
		emergencyPostMark = acceptedLlmEmergencyPosts()
		// Latency mark starts here, deliberately after agent creation — see "Latency
		// measurement" above.
		val cycleStart = TimeSource.Monotonic.markNow()

		// Release the HALF_OPEN probe claim if this cycle ends without reaching a breaker verdict
		// (e.g. the parent coroutine is cancelled mid-inference) — a no-op on every normal path,
		// where recordSuccess/recordFailure have already cleared it. Without the release, the
		// breaker would grant no probe ever again while stuck in HALF_OPEN (#1058 review round).
		try {
			// A fresh sink per cycle, so a cut never leaks into the next cycle (Issue #1342).
			val replies = OllamaCycleReplies()
			var attempt = attemptInference(a, observation, cycleStart, replies)
			if (replies.generationCut) {
				return reportCutCycle(attempt, observation)
			}
			// Issue #1484: an emergency post is an emission too; no retry after it either.
			if (attempt is InferenceAttempt.Failed && !sinkHolder.actedThisCycle() && !postedEmergencyThisCycle()) {
				// One bounded retry (Issue #1058) on a plain failure only — never on a timeout,
				// which would double the 30s stall the breaker exists to avoid, and never after a
				// partial emission: those actions are already posted, and a retry could
				// double-dispatch a second action for the same train. Only the cycle's final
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

				is InferenceAttempt.TimedOut ->
					recordFailureAndFallback(
						latencyMs = result.latencyMs,
						observation = observation,
						exception = null,
						timedOut = true
					) {
						"KoogAgentPlanAdapter: LLM timed out after ${inferenceTimeout.toSeconds()}s — " +
							"applying rule-based fallback (simTime=${observation.snapshot.simTime})"
					}

				is InferenceAttempt.Failed ->
					recordFailureAndFallback(
						latencyMs = result.latencyMs,
						observation = observation,
						exception = result.exception
					) {
						"KoogAgentPlanAdapter: LLM call failed — applying rule-based fallback " +
							"(simTime=${observation.snapshot.simTime})"
					}
			}
		} finally {
			circuitBreaker.abandonProbe()
		}
	}

	/**
	 * The success-path branching (acted via tools / idle station / all-moving / silent-non-idle
	 * station) that used to sit inline in [plan] — extracted so [plan] can reach it after either
	 * a first-try or a retried [InferenceAttempt.Success], both indistinguishable from here on.
	 *
	 * Written as a subjectless `when` (Sonar kotlin:S6511) so the four endings read as the
	 * dispatch table they are; each arm delegates to a named branch fun that owns its own
	 * logging and tick report.
	 *
	 * @param latencyMs Elapsed time of whichever attempt succeeded, from [attemptInference]'s mark.
	 */
	private fun handleSuccess(
		decisions: List<DispatchDecision>,
		latencyMs: Long,
		observation: DispatchObservation
	): List<DispatchDecision> =
		when {
			sinkHolder.actedThisCycle() || decisions.isNotEmpty() ->
				reportActedCycle(decisions, latencyMs, observation)

			isIdleStation(observation) ->
				reportIdleStationNoOp(latencyMs, observation)

			allTrainsMovingWithPathAhead(observation) ->
				reportAllMovingSilent(latencyMs, observation)

			else ->
				consultFallbackOnSilentCycle(latencyMs, observation)
		}

	/**
	 * The [handleSuccess] arm for a cycle that acted — via actuator tools (the emissions were
	 * already posted to the queue through sinkHolder.current) and/or by returning decisions
	 * directly. Either way the LLM did its job this cycle — do NOT fall back (would
	 * double-dispatch). An empty returned list with tool emissions is the normal, successful
	 * outcome: decideAsync always returns empty (see KoogDispatchAgentImpl); the load-bearing
	 * signal is the emission counter.
	 *
	 * The `decisions.isNotEmpty()` disjunct in [handleSuccess] is therefore dead-on-purpose
	 * under the current KoogDispatchAgentImpl: decideAsync posts every decision through actuator
	 * tools and returns an empty list, so `decisions` is always empty here. It is kept as a
	 * defensive guard against a future decideAsync that returns decisions directly (the
	 * contract allows it — `plan` returns `List<DispatchDecision>`); if that ever ships, this
	 * disjunct is what makes those decisions count instead of silently falling back. Do not
	 * reason about it as a live path today.
	 *
	 * The emitted actions further split LLM_ACTIONS from LLM_NO_OP (Issue #834, required
	 * change 2): a cycle whose only tool emission(s) were an explicit no_op is a no-op tick,
	 * not an action tick, even though actedThisCycle() is true for both (see SinkHolder's KDoc
	 * on why no_op counts as "acted" for the double-dispatch guard). The classifier is shared
	 * with the failure path ([outcomeFromEmissions]) so the two cannot drift apart.
	 */
	private fun reportActedCycle(
		decisions: List<DispatchDecision>,
		latencyMs: Long,
		observation: DispatchObservation
	): List<DispatchDecision> {
		val outcome = outcomeFromEmissions()
		logger.debug {
			"KoogAgentPlanAdapter: LLM cycle acted via tools " +
				"(emitted=${sinkHolder.actedThisCycle()}, returned=${decisions.size}) " +
				"(simTime=${observation.snapshot.simTime}); not falling back"
		}
		reportTick(outcome, observation.snapshot.simTime, latencyMs, countOffersFrom = observation)
		return decisions
	}

	/**
	 * The [handleSuccess] arm for a silent cycle on an idle station — no active or queued
	 * trains, so there is genuinely nothing to dispatch. This is a correct, healthy outcome
	 * (Issue #834), not a failure: report it as LLM_NO_OP and do NOT consult the fallback
	 * dispatcher (there is nothing for it to do either, and consulting it would mis-score a
	 * correct cycle as a rule-based-fallback run failure — the exact defect #834 reports).
	 */
	private fun reportIdleStationNoOp(
		latencyMs: Long,
		observation: DispatchObservation
	): List<DispatchDecision> {
		logger.debug {
			"KoogAgentPlanAdapter: LLM cycle produced no decisions and no tool emissions on " +
				"an idle station (no active or queued trains) — reporting LLM_NO_OP, not " +
				"falling back (simTime=${observation.snapshot.simTime})"
		}
		reportTick(TickOutcome.LLM_NO_OP, observation.snapshot.simTime, latencyMs)
		return emptyList()
	}

	/**
	 * The [handleSuccess] arm for a silent cycle while every active train is moving with a
	 * reserved path ahead and nobody is queued (Issue #988) — nothing needed dispatching.
	 * Score it as an LLM success and do NOT consult the fallback (it has nothing to add and
	 * would mis-score the tick).
	 */
	private fun reportAllMovingSilent(
		latencyMs: Long,
		observation: DispatchObservation
	): List<DispatchDecision> {
		logger.debug {
			"KoogAgentPlanAdapter: LLM cycle produced no decisions and no tool emissions while all " +
				"trains move with a path ahead — reporting LLM_SILENT_ALL_MOVING, not falling back " +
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
	 * The [handleSuccess] arm for a silent cycle on a station that is NOT idle (there is an
	 * active or queued train the LLM left unaddressed): consult the fallback dispatcher, so
	 * its decisions are dispatched or it confirms the tick was never actionable (Issue #927).
	 * [runFallback]'s KDoc owns the outcome classification for that consultation.
	 */
	private fun consultFallbackOnSilentCycle(
		latencyMs: Long,
		observation: DispatchObservation
	): List<DispatchDecision> =
		runFallback(observation = observation, latencyMs = latencyMs, outcomeFromFallbackOracle = true) {
			logger.warn {
				"KoogAgentPlanAdapter: LLM cycle produced no decisions and no tool emissions — " +
					"consulting rule-based fallback (simTime=${observation.snapshot.simTime})"
			}
		}

	/**
	 * The shared failure-branch sequence for [plan]'s TimedOut/Failed endings (extracted in the
	 * #1058 review round — the two branches were near-identical and must not drift apart):
	 * record the failure with [circuitBreaker] — a health signal even when the fallback is
	 * suppressed — then either run the rule-based fallback ([warnLog] names which failure
	 * happened), or, when the cycle already emitted actuator actions, keep those posted emissions
	 * as the cycle's result.
	 *
	 * ## Partial emissions suppress the fallback
	 *
	 * A cycle that emitted an actuator action and then failed has already posted that action
	 * through [sinkHolder]'s queue-posting wrapper. Layering the fallback's own independently
	 * decided action on top would double-dispatch for the same train — the same hazard the
	 * success path's guard exists to prevent, extended to the failure paths in the #1058 review
	 * round. The failure still reaches [circuitBreaker] (the LLM is unhealthy regardless), and
	 * the tick is reported through the emission classification ([outcomeFromEmissions]) rather
	 * than [TickOutcome.RULE_FALLBACK]: the LLM did act this cycle.
	 *
	 * ## Decision input (Issue #1343)
	 *
	 * Both endings that reach this function — timeout and exception — come after an inference
	 * window during which the simulation kept running, so [fallbackDispatcher] decides on
	 * [latestObservationOr]'s result, not on [observation] — see the class KDoc's "Fallback
	 * decision input" table for every fallback cause. The read happens inside [runFallback]'s
	 * decide step, after the tick has been reported, so a throwing read is accounted exactly like
	 * a throwing fallback. The circuit-breaker failure and the reported tick keep [observation]'s
	 * sim time.
	 *
	 * @param latencyMs Elapsed time of the failed attempt, from [attemptInference]'s mark — for a
	 *   timeout, the elapsed time IS the deadline (see [plan]'s "Latency measurement" KDoc).
	 * @param observation The cycle's own observation: carries the cycle's sim time, and feeds the
	 *   fallback only when no newer published state is available (see "Decision input").
	 * @param exception The failure's exception, or `null` for a timeout — the helper attaches it
	 *   to whichever warn line this cycle logs, so a real failure's stack trace is never lost.
	 * @param fallbackWarnMessage Branch-specific warn message, logged only on the fallback path
	 *   (handed to [runFallback] as its [logAction]). The partial-emission path logs its own
	 *   message instead, because "applying rule-based fallback" would be a lie there.
	 */
	private fun recordFailureAndFallback(
		latencyMs: Long,
		observation: DispatchObservation,
		exception: Throwable?,
		timedOut: Boolean = false,
		fallbackWarnMessage: () -> String
	): List<DispatchDecision> {
		circuitBreaker.recordFailure(observation.snapshot.simTime)
		val emergencyPosted = postedEmergencyThisCycle()
		if (sinkHolder.actedThisCycle() || emergencyPosted) {
			logger.warn(exception) {
				"KoogAgentPlanAdapter: LLM cycle failed after a partial emission — keeping the " +
					"emitted actions, suppressing retry and fallback (simTime=${observation.snapshot.simTime})"
			}
			// Issue #1484: a timeout after an emergency post is TIMEOUT_WITH_EMERGENCY, ahead of the emission outcome.
			val outcome = if (timedOut && emergencyPosted) TickOutcome.TIMEOUT_WITH_EMERGENCY else outcomeFromEmissions()
			reportTick(outcome, observation.snapshot.simTime, latencyMs, countOffersFrom = observation)
			return emptyList()
		}
		return runFallback(
			observation = observation,
			latencyMs = latencyMs,
			outcomeFromFallbackOracle = false,
			decisionInput = { latestObservationOr(observation) },
			logAction = { logger.warn(exception) { fallbackWarnMessage() } }
		)
	}

	/**
	 * The cycle ending for a generation cut by the model profile's `num_predict` (Issue #1342) —
	 * see the class KDoc's "A generation cut by `num_predict` acts on nothing". Whatever the attempt
	 * returned (an answer, a failure on the cut reply, or a timeout after a cut reply), the cut is
	 * what left the cycle without a usable answer.
	 *
	 * Records a circuit-breaker failure (the cut spent the cycle's budget for nothing). A cycle that
	 * already emitted keeps its emissions and is reported through [outcomeFromEmissions], exactly as
	 * the partial-emission arm of [recordFailureAndFallback]; after the emission seal those
	 * emissions always came from complete replies of the cycle. Otherwise the tick is
	 * [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.THINKING_TRUNCATED], and nothing acts: no
	 * retry, no fallback, an empty decision list.
	 *
	 * Both arms are fallback-skipping endings, so both count the cycle's NEXT SECTION offers with
	 * [countOffersFrom], exactly as [reportActedCycle] and the partial-emission arm do (Issue
	 * #1302): the cut ending leaves a queued train's offered extension unrequested, the same way
	 * the emissions arms do. Counts nothing only when the count was never attempted or threw — see
	 * [countNextSectionOffers].
	 *
	 * Both arms report [TickRecord.generationCut] on their tick (the owner ruling of the
	 * 2026-11-27 round): [DefaultDispatcherRunRecorder] counts the cut cycles into
	 * [DispatcherRunSnapshot.generationCutCycles], so a run JSON names every cycle a cut hit
	 * regardless of the outcome its emissions classified.
	 */
	private fun reportCutCycle(
		attempt: InferenceAttempt,
		observation: DispatchObservation
	): List<DispatchDecision> {
		val simTime = observation.snapshot.simTime
		circuitBreaker.recordFailure(simTime)
		val emergencyPosted = postedEmergencyThisCycle()
		if (sinkHolder.actedThisCycle() || emergencyPosted) {
			logger.warn {
				"KoogAgentPlanAdapter: LLM generation was cut by num_predict after an emission — keeping " +
					"the emitted actions, no retry and no fallback (simTime=$simTime)"
			}
			reportTick(
				// Issue #1484: a cut after an emergency post is TIMEOUT_WITH_EMERGENCY, never TIMEOUT_NOOP.
				if (emergencyPosted) TickOutcome.TIMEOUT_WITH_EMERGENCY else outcomeFromEmissions(),
				simTime,
				attempt.latencyMs,
				countOffersFrom = observation,
				generationCut = true
			)
			return (attempt as? InferenceAttempt.Success)?.decisions ?: emptyList()
		}
		logger.warn {
			"KoogAgentPlanAdapter: LLM generation was cut by num_predict (done_reason=length) — the " +
				"cycle acts on nothing, no retry and no fallback (simTime=$simTime)"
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
	 * The latest published observation from [latestObservationReader] when it is at least as new
	 * as [cycleObservation], otherwise [cycleObservation] — always one whole observation, never a
	 * combination of the two. A defensively ignored older state, no reader and nothing published
	 * yet all mean [cycleObservation]. See the class KDoc's "Fallback decision input".
	 */
	private fun latestObservationOr(cycleObservation: DispatchObservation): DispatchObservation {
		val latest = latestObservationReader?.read() ?: return cycleObservation
		return if (latest.snapshot.simTime < cycleObservation.snapshot.simTime) cycleObservation else latest
	}

	/** The emergency-queue mark of the cycle in progress ([acceptedLlmEmergencyPosts] at its start; Issue #1484). */
	@Volatile
	private var emergencyPostMark: Long = 0L

	/** How many `LLM` posts the emergency queue has accepted so far; 0 without a queue. */
	private fun acceptedLlmEmergencyPosts(): Long = emergencyQueue?.acceptedPostsBy(ActionAuthor.LLM) ?: 0L

	/** Whether a tool of the cycle in progress posted an emergency command the queue accepted (Issue #1484). */
	private fun postedEmergencyThisCycle(): Boolean = acceptedLlmEmergencyPosts() > emergencyPostMark

	/**
	 * Classifies an acting cycle from its emissions: [TickOutcome.LLM_ACTIONS], or
	 * [TickOutcome.LLM_NO_OP] when every emission this cycle was an explicit `no_op` (Issue #834,
	 * required change 2). Shared by the success path ([handleSuccess]) and the failure path
	 * ([recordFailureAndFallback]) since the #1058 review round, so the two classify identically.
	 *
	 * An empty emission list classifies as [TickOutcome.LLM_ACTIONS]: [handleSuccess] also calls
	 * this for a cycle that returned decisions directly (the defensive `decisions.isNotEmpty()`
	 * disjunct), where "no no_op among zero emissions" means the actions came back as the return
	 * value — the action case.
	 */

	private fun outcomeFromEmissions(): TickOutcome {
		val emitted = sinkHolder.emittedActionsThisCycle()
		return if (emitted.isNotEmpty() && emitted.all { it is DispatchAction.NoOp }) {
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
					"the LLM call and using the rule-based fallback until it probes recovery " +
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
	 * Runs the shared rule-based-fallback sequence: log via [logAction], consult
	 * [fallbackDispatcher], then report the [TickOutcome] the consultation earned.
	 * Shared by every fallback site in this adapter — agent-creation failure, circuit-breaker
	 * skip (Issue #1058), inference timeout and LLM exception in [plan], plus the empty LLM cycle
	 * on a non-idle station in [handleSuccess] — so they cannot drift out of sync with each other.
	 *
	 * ## Outcome classification (Issue #927)
	 *
	 * For [outcomeFromFallbackOracle] == `true` (the LLM answered silently on a non-idle
	 * station), the reported outcome depends on what [fallbackDispatcher] actually found:
	 * - `decide()` returns at least one **actionable** decision (not just
	 *   [DispatchDecision.NoAction]) → [TickOutcome.RULE_FALLBACK] — a genuine miss, the fallback
	 *   actually dispatches something the LLM should have caught.
	 * - `decide()` returns **only [DispatchDecision.NoAction]** →
	 *   [TickOutcome.LLM_SILENT_NONACTIONABLE] — the fallback oracle confirms the tick was never
	 *   actionable in the first place.
	 *
	 * Note: the [Dispatcher.decide] contract guarantees the returned list is never empty
	 * (implementations return `listOf(NoAction)` when nothing is actionable), so the split is on
	 * whether the decisions contain anything actionable — not on list emptiness. An `isEmpty()`
	 * check would be dead code against any contract-compliant dispatcher and would let the
	 * non-actionable classification never fire in production.
	 *
	 * For [outcomeFromFallbackOracle] == `false` (inference timeout, LLM exception) the LLM path
	 * itself failed — whatever [fallbackDispatcher] returns is always reported as [TickOutcome.RULE_FALLBACK],
	 * unchanged from before #927: a timed-out or exception-throwing cycle is a genuine LLM-side
	 * failure regardless of how many decisions the fallback happens to find.
	 *
	 * ## Tick-accounting ordering
	 *
	 * When [outcomeFromFallbackOracle] is `false` the tick is reported BEFORE
	 * [fallbackDispatcher.decide] is called, so a throwing fallback cannot drop the cycle from
	 * tick accounting (the pre-#927 ordering). When it is `true` the tick is reported AFTER
	 * `decide()` returns, because the outcome depends on the oracle's result; if `decide()` throws
	 * there, the catch below reports a degraded `RULE_FALLBACK` before the exception propagates
	 * (#1058 review round — the pre-#1058 restructure of [plan] left this throw with no handler
	 * at all, silently dropping the cycle from accounting). Either way the cycle is accounted for
	 * exactly once, never silently dropped and (unlike the pre-#713 two-callback listener path)
	 * never double-counted. A [CancellationException] is re-thrown without reporting: a cancelled
	 * run is ending, and a cancellation is not a fallback failure.
	 *
	 * @param latencyMs Cycle latency to report alongside the tick, or `null` if no meaningful
	 *   inference attempt was measured for this cycle — see [plan]'s "Latency measurement" KDoc.
	 * @param outcomeFromFallbackOracle `true` to let [fallbackDispatcher]'s result select the
	 *   reported outcome — the silent-cycle case, where the dispatcher is consulted as an oracle
	 *   and finding nothing actionable means [TickOutcome.LLM_SILENT_NONACTIONABLE]. `false` to
	 *   report [TickOutcome.RULE_FALLBACK] unconditionally, because the LLM path itself failed.
	 * @param decisionInput What [fallbackDispatcher] decides on — [observation] itself unless the
	 *   caller supplies another whole observation ([recordFailureAndFallback] and the
	 *   agent-creation failure in [plan], Issue #1343).
	 *   [observation] still carries the reported sim time.
	 */
	private fun runFallback(
		observation: DispatchObservation,
		latencyMs: Long?,
		outcomeFromFallbackOracle: Boolean,
		decisionInput: () -> DispatchObservation = { observation },
		logAction: () -> Unit
	): List<DispatchDecision> {
		logAction()
		// The oracle does not select the outcome (timeout/exception): always RULE_FALLBACK. Report
		// the tick BEFORE consulting the fallback — and before building its input — so a throwing
		// fallback or input read cannot drop it from accounting.
		if (!outcomeFromFallbackOracle) {
			reportTick(TickOutcome.RULE_FALLBACK, observation.snapshot.simTime, latencyMs)
			return fallbackDispatcher.decide(decisionInput())
		}
		// Oracle-selected: the outcome depends on what the fallback oracle finds, so decide()
		// must run before the tick is reported. If decide() throws, report a degraded
		// RULE_FALLBACK before propagating — the cycle is still accounted for exactly once,
		// never silently dropped (#1058 review round restores the #927/#999 invariant).
		// Only the silent non-idle cycle consults the oracle, so its tick names its correlation
		// cycle: the decisions posted for it are the fallback's, computed on the kept cycle
		// observation (Issue #1365 counts their stale-origin refusals). Reporting only.
		val silentCycleIndex = commandQueue.currentCorrelationCycle()
		val decisions =
			try {
				fallbackDispatcher.decide(decisionInput())
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				reportTick(TickOutcome.RULE_FALLBACK, observation.snapshot.simTime, latencyMs, silentCycleIndex)
				throw e
			}
		// The Dispatcher contract guarantees decide() never returns empty (it returns
		// listOf(NoAction) when nothing is actionable), so classify on whether the fallback
		// found anything genuinely actionable, not on list emptiness.
		val nothingActionable = decisions.all { it is DispatchDecision.NoAction }
		val outcome =
			if (nothingActionable) {
				TickOutcome.LLM_SILENT_NONACTIONABLE
			} else {
				TickOutcome.RULE_FALLBACK
			}
		reportTick(outcome, observation.snapshot.simTime, latencyMs, silentCycleIndex)
		return decisions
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
	 * predicate above without being a real idle tick, so a cycle observing it must keep the
	 * pre-#834 fallback behaviour. Checked by reference identity (`!==`) against the singleton,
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
	 * All of the following must hold, otherwise the pre-#988 fallback path runs:
	 * - the snapshot is not the [SimulationSnapshot.EMPTY] placeholder (checked by reference, see
	 *   [isIdleStation]);
	 * - [DispatchObservation.unapprovedTrains] is empty — a queued train needs the fallback to be
	 *   admitted;
	 * - there is at least one train position;
	 * - for every train position a perception exists, its `velocity` is above zero and its
	 *   `signalAheadName` is non-null (null means no path is reserved ahead). A missing
	 *   perception means "not proven" and also falls through to the fallback;
	 * - no block input (inner or outer) is one where the fallback would reserve a path
	 *   ([needsPathExtension]): a moving train with a signal ahead may still be owed a route
	 *   extension, and without it the train brakes to a stop.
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
	 * Whether the rule-based fallback would reserve a forward path from [input]. Mirrors the state
	 * conditions of `RuleBasedDispatcher.checkInput` (it does not model the same-tick separator
	 * claim, a missing next separator, or the Issue #1244 guard that skips an awaiting input whose
	 * pick is the end of the route it already holds, so it may say `true` where the dispatcher
	 * would defer, which only keeps the fallback and is therefore safe):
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
			TrackFacility.State.FREE -> false
			TrackFacility.State.OCCUPIED ->
				input.isApproachingThisInput && (!input.pathAlreadyExtendedBeyond || input.awaitingRouteExtension)
			TrackFacility.State.RESERVED -> input.pathSetUpTowardThisInput && !input.pathAlreadyExtendedBeyond
		}

	/**
	 * Publishes one completed cycle to the tick listener and to [cycleHistory].
	 *
	 * A single funnel rather than a call pair at each cycle ending: the history and
	 * the tick taxonomy must never disagree about how a cycle ended, and they cannot drift if
	 * there is only one place that reports both.
	 *
	 * The recorded actions are read from [sinkHolder], so they are what the **agent** emitted.
	 * On a `RULE_FALLBACK` cycle that list is normally empty even though the fallback dispatcher
	 * did act — deliberately: [cycleHistory] is the model's memory of its own behaviour, and the
	 * outcome name already tells it the cycle was taken over.
	 *
	 * @param latencyMs Cycle latency measured by [plan] (see its "Latency measurement" KDoc), or
	 *   `null` when this cycle never reached the measured window. Forwarded to
	 *   [TickRecord.latencyMs]; not part of [cycleHistory] (the model's own memory does not need
	 *   its own timing).
	 * @param silentNonIdleCycleIndex Forwarded to [TickRecord.silentNonIdleCycleIndex]: set only by
	 *   [runFallback] for a silent cycle on a non-idle station (Issue #1365).
	 * @param countOffersFrom The observation whose NEXT SECTION offers this ending skipped the
	 *   rule-based fallback over — the four fallback-skipping endings ([reportActedCycle], the
	 *   partial-emission arm of [recordFailureAndFallback], both arms of [reportCutCycle],
	 *   [reportAllMovingSilent]) pass it, and this method counts [TickRecord.nextSectionOffers] from
	 *   it internally (Issue #1302, see [countNextSectionOffers]). Deliberately not part of
	 *   [cycleHistory]: the history feeds later prompts, and this count is reporting only. `null` —
	 *   the endings where the fallback ran on the whole cycle — counts nothing and reports a plain
	 *   not-measured `null` count, exactly the pre-#1302 fallback endings; the parameter carries the
	 *   signal, so behaviour is never keyed on [outcome].
	 * @param timeoutNoOpCause Forwarded to [TickRecord.timeoutNoOpCause]; set exactly when [outcome]
	 *   is [TickOutcome.TIMEOUT_NOOP] — today only by [reportCutCycle] (Issue #1342).
	 */
	private fun reportTick(
		outcome: TickOutcome,
		simTime: Double,
		latencyMs: Long?,
		silentNonIdleCycleIndex: Long? = null,
		countOffersFrom: DispatchObservation? = null,
		timeoutNoOpCause: TimeoutNoOpCause? = null,
		generationCut: Boolean = false
	) {
		val (nextSectionOffers, nextSectionOffersFailed) = countNextSectionOffers(countOffersFrom)
		tickListeners.onTick(
			TickRecord(
				outcome,
				simTime,
				timeoutNoOpCause = timeoutNoOpCause,
				latencyMs = latencyMs,
				silentNonIdleCycleIndex = silentNonIdleCycleIndex,
				nextSectionOffers = nextSectionOffers,
				nextSectionOffersFailed = nextSectionOffersFailed,
				generationCut = generationCut
			)
		)
		cycleHistory.record(simTime, outcome, sinkHolder.emittedActionsThisCycle())
	}

	/**
	 * Counts the NEXT SECTION hops [observation]'s cycle message offered and the LLM left without an
	 * accepted `request_route` (Issue #1302, step 1 "record" of #992 F8) — see
	 * [NextSectionOfferCount] for what "accepted" means. A `null` [observation] — a fallback ending,
	 * where the fallback ran on the whole cycle so no offer is left behind by the guard —
	 * yields the plain not-measured `null to false` pair without invoking the counter.
	 *
	 * Called only by [reportTick], for exactly the four cycle endings that skip the rule-based
	 * fallback: [reportActedCycle], the partial-emission arm of [recordFailureAndFallback], both
	 * arms of [reportCutCycle], and [reportAllMovingSilent]. The count is reporting only: it never
	 * feeds a decision, the emissions or [cycleHistory].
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
			null -> null to false
			else ->
				try {
					nextSectionOfferCounter.count(observation, sinkHolder.emittedActionsThisCycle()) to false
				} catch (e: Exception) {
					logger.warn(e) {
						"KoogAgentPlanAdapter: counting the skipped NEXT SECTION offers failed — recording the " +
							"count as failed (simTime=${observation.snapshot.simTime})"
					}
					null to true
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
