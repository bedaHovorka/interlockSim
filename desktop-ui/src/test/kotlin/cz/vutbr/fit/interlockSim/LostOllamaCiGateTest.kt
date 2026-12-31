/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.ThrottlingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.agents.SkippedTrainsNote
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunReportAggregator
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStamp
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.CycleTickHistory
import cz.vutbr.fit.interlockSim.testutil.DispatcherCycleLatch
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.MockOllamaServer
import cz.vutbr.fit.interlockSim.testutil.ScriptedOllamaModel
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The CI gate of the SP10 wired proof (Issue #1621): with no Ollama, a model lost mid-run ends in a recorded cause
 * and a failed run, never in a silent stall and never in a hidden rule action.
 *
 * A [MockOllamaServer] stands in for Ollama on `cervenyUjezdAI`, with the real wiring (real preflight, real Koog
 * agent, real adapter, real routed pipeline). `/api/show` always answers with the `tools` capability, so the
 * preflight of #1626 passes. `/api/chat` is answered by [ScriptedOllamaModel] (it approves and routes as the prompt
 * asks) until the [K_CHAT_REQUEST]-th chat request; from then on every chat request is read and its connection
 * dropped. Only `/api/chat` requests count: one cycle may make several in its tool loop, and the transport retries
 * a dropped one. The run is latched to its dispatcher ([DispatcherCycleLatch]): each control step is one cycle, and
 * each chat request waits until the control step of its own cycle has drained, so a batch observed at a tick drains
 * at the next step and the test never relies on the simulation being slower than the dispatcher. Nothing sleeps.
 *
 * The per-cycle causes come from the run's per-cycle tick history ([CycleTickHistory], the reader of every cycle's
 * `TickRecord`); cycle k is the cycle of the k-th chat request, and the test checks it is the first `TRANSPORT`
 * silent cycle. Then, all in one test:
 *
 * 1. no command of cycle k or later reaches the low-level queue (the batch of cycle k−1 may still drain), at least
 *    one `LLM` command drained before k, every drained command is the model's and no rule, safety-net or operator
 *    author acted (no hidden rule action), the run JSON counts the expiry and orphan-sweep acts under their authors
 *    as their own sources counted them and the watchdog's stop once, and no train is admitted after the last drained
 *    command;
 * 2. every cycle from k on is silent with `TRANSPORT` (a failed call, #1635) or `BREAKER_OPEN` (an open
 *    `LlmCircuitBreaker`, #1413), the first one `TRANSPORT`; the per-cause totals of the history equal
 *    `silentCyclesByCause` of the run JSON; the skipped-trains note of #1413 is recorded for each cycle, and every
 *    chat request from k on carries the note of the cycle before it (breaker cycles send no request);
 * 3. at the step at which the end cause is written, every train that is not inside a route it already holds stands
 *    at a signal at STOP;
 * 4. the idle-work trigger of #1485 ends the run with `DISPATCHER_IDLE` (never the failure bound of #1585: an LLM
 *    error the adapter records as a silent cycle is no failure, R7; there is no `LLM_UNAVAILABLE` cause); the run
 *    JSON is written, the run is not clean (`CleanRunRule`) and `runPassed` is false.
 *
 * **Warm-up failure.** If the model warm-up at agent creation failed first (here it does not: the warm-up is an
 * `/api/generate` request, which the mock answers), #1635 counts that cycle as `TRANSPORT` too, so clause 2 holds
 * either way.
 */
@Tag("integration-test")
@DisplayName("SP10 CI gate: a model lost mid-run ends DISPATCHER_IDLE with recorded causes (Issue #1621)")
class LostOllamaCiGateTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** One latched run with its mock, history and the cycle of each chat request. */
	private class GateRun(
		val snapshot: DispatcherRunSnapshot,
		val history: CycleTickHistory,
		val requestCycles: List<Int>,
		val requestBodies: List<String>,
		val stamps: List<CommandStamp>,
		val admittedAtStep: List<Pair<Long, Set<String>>>,
		val aggregatorRunPassed: Boolean,
		val latch: DispatcherCycleLatch,
		val leftovers: RunLeftovers
	) {
		val cycles: List<CycleTickHistory.Cycle> = history.cycles()
		val endSnapshot: SimulationSnapshot? get() = latch.endSnapshot
		val drainGateTimeouts: Int get() = latch.drainGateTimeouts

		/** The run's own skipped-trains note after each cycle ([DispatcherCycleLatch.notesAfterCycles]). */
		val notes: List<String> = latch.notesAfterCycles
		val automaticActs: Map<ActionAuthor, Long> get() = leftovers.automaticActs
		val leftoverBatches: List<LowLevelBatch> get() = leftovers.batches
		val cycleK: Int get() = requestCycles[K_CHAT_REQUEST - 1]
		val tickK: Long get() = cycles[cycleK].observedTick
	}

	/** What is read from the run's own sources once it ended and its threads were joined. */
	private class RunLeftovers(
		/** The automatics' acts per author, from their own sources (expiry, orphan sweep). */
		val automaticActs: Map<ActionAuthor, Long>,
		/** The batches still on the low-level queue. */
		val batches: List<LowLevelBatch>
	)

	private fun useOllamaAt(endpoint: String) {
		getKoin().loadModules(
			listOf(
				module {
					single<OllamaExecutorConfig> { OllamaExecutorConfig(ollamaEndpoint = endpoint) }
					single<ModelfileHashSource> { OllamaModelfileHashSource(endpoint, SHOW_TIMEOUT) }
					scope<DefaultSimulationContext> { scoped { ModelProfileHolder(awaitBound = SHOW_TIMEOUT) } }
					single<DispatcherRunConfig> { DispatcherRunConfig(idleBoundSimSeconds = SHORT_IDLE_BOUND) }
					// A live LLM run takes its idle bound from its model profile (Issue #1587).
					single<DispatcherModelProfile> {
						checkNotNull(DispatcherModelProfiles.shipped.byTag(ScriptedOllamaModel.MODEL))
							.copy(idleBoundSimSeconds = SHORT_IDLE_BOUND)
					}
				}
			),
			allowOverride = true
		)
	}

	private fun gateContext(root: Path): DefaultSimulationContext {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createCervenyUjezdAIExample",
				ExampleNames.CERVENY_UJEZD_AI,
				END_TIME.toInt().toString()
			).tracked()
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		// Test speed only: the pacing controller stays the same instance; the latch, not the clock, paces the run.
		// Issue #1618: an LLM run's controller is the pacing controller; the user's throttle is its delegate.
		val controller = context.scope.publishedOrNull<SimulationController>()
		(((controller as? PacingSimulationController)?.delegate ?: controller) as? ThrottlingSimulationController)
			?.speedMultiplier = ThrottlingSimulationController.MAX_SPEED
		return context
	}

	/** Records the trains admitted so far after each latched step (the latch's own wrapper runs inside it). */
	private fun recordAdmissions(loop: ShuntingLoop): List<Pair<Long, Set<String>>> {
		val steps = CopyOnWriteArrayList<Pair<Long, Set<String>>>()
		val admitted = linkedSetOf<String>()
		val latched = checkNotNull(loop.controlStepListener)
		loop.controlStepListener =
			ControlStepListener {
				latched.onControlStep()
				loop.getApprovedTrains().mapTo(admitted) { it.name }
				steps += loop.latestDispatchLoopSnapshot().tick to admitted.toSet()
			}
		return steps
	}

	private fun runGate(root: Path): GateRun =
		MockOllamaServer().use { ollama ->
			useOllamaAt(ollama.baseUrl)
			ollama.chatReply = ScriptedOllamaModel::reply
			ollama.dropChatFrom = K_CHAT_REQUEST
			val context = gateContext(root)
			val loop = context.mainProcess as ShuntingLoop
			val history = CycleTickHistory.attachTo(context)
			val requestCycles = CopyOnWriteArrayList<Int>()
			val latch = DispatcherCycleLatch.installOn(context, history)
			// The cycle in progress is the next one the history records. Its chat request waits for the drain of its
			// own control step, so the batch it leads to cannot reach that same drain (see DispatcherCycleLatch).
			ollama.onChatRequest = { _, _ ->
				val cycle = history.size
				requestCycles += cycle
				latch.awaitDrainOf(cycle)
			}
			val admissions = recordAdmissions(loop)
			val pipeline = checkNotNull(context.scope.publishedOrNull<RoutedPipeline>())
			val sweeper = checkNotNull(context.scope.publishedOrNull<OrphanReservationSweeper>())
			val expiry = context.getRoutingServices().getExpiryTotalsQuery()

			get<Main>().runExampleContext(context, END_TIME, ExampleNames.CERVENY_UJEZD_AI)
			// The run has ended and its dispatcher thread is joined: the note of the last cycle is final.
			latch.recordRemainingNotes()
			// Nothing drains any more: what is still queued never reached the railway.
			val leftoverBatches = pipeline.queue.drain()

			val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
			GateRun(
				snapshot = snapshot,
				history = history,
				requestCycles = requestCycles.toList(),
				requestBodies = ollama.chatBodies,
				stamps = pipeline.stamps.stamps(),
				admittedAtStep = admissions.toList(),
				aggregatorRunPassed = RunReportAggregator(DefaultRunSnapshotStore(root)).runPassed(snapshot),
				latch = latch,
				leftovers =
					RunLeftovers(
						automaticActs =
							mapOf(
								ActionAuthor.EXPIRY to
									(expiry.wholeHoldingExpiryActs + expiry.tailExpiryActs + expiry.requestExpiryActs)
										.toLong(),
								ActionAuthor.ORPHAN_SWEEP to
									(sweeper.staleActCount + sweeper.partialActCount + sweeper.phantomActCount).toLong()
							),
						batches = leftoverBatches
					)
			)
		}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `a model lost at the k-th chat request stops all commands, records every cycle's cause and ends idle`(
		@TempDir root: Path
	) {
		val run = runGate(root)

		assertThat(run.drainGateTimeouts, name = "chat requests not released by their cycle's drain").isEqualTo(0)
		assertThat(run.requestCycles.size, name = "chat requests").isGreaterThan(K_CHAT_REQUEST)
		val firstTransport = run.cycles.firstOrNull { it.silentCause == SilentCycleCause.TRANSPORT }
		assertThat(firstTransport?.index, name = "the first TRANSPORT cycle is the cycle of the k-th chat request")
			.isEqualTo(run.cycleK)

		assertNoCommandFromCycleK(run)
		assertSilentCyclesFromK(run)
		assertTrainsStandAtStop(run)
		assertEndedIdle(run)
	}

	/** Clause 1 and the acceptance's "at least one LLM command drained before cycle k". */
	private fun assertNoCommandFromCycleK(run: GateRun) {
		// The latch's drain gate: no batch reaches the drain of the step that observed it.
		assertThat(run.stamps.filter { it.drainTick <= it.observedTick }, name = "commands drained at their own tick")
			.isEmpty()
		assertThat(run.stamps.filter { it.observedTick >= run.tickK }, name = "commands of cycle k or later")
			.isEmpty()
		// Nor is one left on the queue at the run end, and the run JSON's undrained cycles are only those left there.
		val queuedFromK = run.leftoverBatches.filter { it.observedTick >= run.tickK }
		assertThat(queuedFromK, name = "batches of cycle k or later left on the queue").isEmpty()
		assertThat(run.snapshot.cyclesUndrained, name = "undrained cycles in the run JSON")
			.isEqualTo(run.leftoverBatches.size.toLong())
		val llmBeforeK = run.stamps.filter { it.observedTick < run.tickK && it.command.author == ActionAuthor.LLM }
		assertThat(llmBeforeK, name = "LLM commands drained before cycle k").isNotEmpty()
		assertThat(run.snapshot.actionsByAuthor[ActionAuthor.LLM.name] ?: 0L, name = "LLM actions in the run JSON")
			.isGreaterThan(0L)
		// No hidden rule action: every drained command is the model's; no rule, safety-net or operator author acted.
		assertThat(run.stamps.map { it.command.author }.toSet(), name = "authors of the drained commands")
			.containsOnly(ActionAuthor.LLM)
		val hiddenActions =
			listOf(ActionAuthor.RULE_BASED, ActionAuthor.RULE_FALLBACK, ActionAuthor.SAFETY_NET, ActionAuthor.OPERATOR)
				.map { it.name }
				.filter { (run.snapshot.actionsByAuthor[it] ?: 0L) != 0L }
		assertThat(hiddenActions, name = "rule, safety-net and operator authors that acted (run JSON)").isEmpty()
		// An automatic that still acts after k (expiry, sweep) is counted by its author: the run JSON's count under
		// that author equals the acts its own source counted. The watchdog's one act is the stop of the run.
		run.automaticActs.forEach { (author, acts) ->
			assertThat(run.snapshot.actionsByAuthor[author.name] ?: 0L, name = "$author actions vs its source's acts")
				.isEqualTo(acts)
		}
		assertThat(run.snapshot.actionsByAuthor[ActionAuthor.WATCHDOG.name], name = "WATCHDOG actions").isEqualTo(1L)
		assertThat(run.snapshot.unattributedApplies, name = "unattributed actions").isEqualTo(0L)
		// A train is admitted by a drained approval, so the last drain is the last step at which an admission may
		// still follow from a command; anchoring on cycle k instead would also forbid the drain of cycle k-1's batch.
		val lastDrain = run.stamps.maxOf { it.drainTick }
		val admittedAtLastDrain = run.admittedAtStep.last { it.first <= lastDrain }.second
		val admittedLater = run.admittedAtStep.last().second - admittedAtLastDrain
		assertThat(admittedLater, name = "trains admitted after the last drained command").isEmpty()
	}

	/** Clause 2: every cycle from k on is TRANSPORT or BREAKER_OPEN, counted, and the note travels. */
	private fun assertSilentCyclesFromK(run: GateRun) {
		val fromK = run.cycles.drop(run.cycleK)
		assertThat(fromK.map { it.silentCause }.toSet(), name = "causes from cycle k on")
			.containsOnly(SilentCycleCause.TRANSPORT, SilentCycleCause.BREAKER_OPEN)
		assertThat(fromK.first().silentCause, name = "cause of cycle k").isEqualTo(SilentCycleCause.TRANSPORT)
		assertThat(fromK.count { it.silentCause != null }, name = "silent cycles from k on").isEqualTo(fromK.size)
		assertThat(run.cycles.size.toLong(), name = "cycles in the history").isEqualTo(run.snapshot.totalTicks)
		val recorded = checkNotNull(run.snapshot.silentCyclesByCause).filterValues { it != 0L }
		assertThat(
			run.history.silentCyclesByCause(),
			name = "history totals per cause vs silentCyclesByCause"
		).isEqualTo(recorded)
		// The note is recorded for each cycle: a TRANSPORT cycle showed its message (offers counted), a breaker skip
		// showed none and keeps the trains of the last message.
		fromK.forEach { cycle ->
			val offers = cycle.record.nextSectionOffers
			if (cycle.silentCause == SilentCycleCause.TRANSPORT) {
				assertThat(offers, name = "offers counted in TRANSPORT cycle ${cycle.index}").isNotNull()
			} else {
				assertThat(offers, name = "offers of breaker cycle ${cycle.index}").isNull()
			}
		}
		assertNotesTravel(run)
	}

	/**
	 * Every chat request from k on carries the skipped-trains note of the cycle before it, as the run rendered it. An
	 * empty note is no block at all, so such a request must carry no note block.
	 */
	private fun assertNotesTravel(run: GateRun) {
		check(run.cycleK > 0) { "Cycle k is the run's first cycle: no cycle before it has a note to carry" }
		assertThat(run.notes.size, name = "cycles with a recorded note").isEqualTo(run.cycles.size)
		val fromK = run.requestCycles.indices.filter { it >= K_CHAT_REQUEST - 1 }
		fromK.forEach { request ->
			val cycle = run.requestCycles[request]
			assertThat(run.cycles[cycle].silentCause, name = "cause of the cycle of chat request ${request + 1}")
				.isEqualTo(SilentCycleCause.TRANSPORT)
			val note = run.notes[cycle - 1]
			val body = run.requestBodies[request]
			if (note.isEmpty()) {
				assertThat(body.contains(NOTE_HEADER), name = "a note block in chat request ${request + 1}").isFalse()
			} else {
				val carried = body.contains(jsonEscaped(note))
				assertThat(carried, name = "note of cycle ${cycle - 1} in chat request ${request + 1}").isTrue()
			}
		}
		val namedTrains = fromK.map { run.notes[run.requestCycles[it] - 1] }.filter { it.isNotEmpty() }
		assertThat(namedTrains, name = "requests from k on whose note names a skipped train").isNotEmpty()
	}

	/**
	 * Clause 3, at the step at which the end cause is written. A train is inside a route it holds while it still has
	 * that route ahead of it: an entered route of its own that covers its front block, unless it stands at that
	 * route's target signal (the route is then travelled to its end and only its last block is still held). A train
	 * stands at a signal only when it is stopped at that signal's stop line ([standsAtSignal]), never somewhere short
	 * of it.
	 */
	private fun assertTrainsStandAtStop(run: GateRun) {
		val end = checkNotNull(run.endSnapshot) { "no snapshot of the end step" }
		val sectionOfBlock = end.blocks.associate { it.blockId to it.sectionId }
		val perceptions = end.trainPerceptions.associateBy { it.trainId }
		val outsideOwnRoute =
			end.trainPositions.filterNot { train ->
				val section = sectionOfBlock[train.frontSectionName]
				val perception = perceptions[train.trainId]
				val standingAt = perception?.takeIf { standsAtSignal(it) }?.signalAheadName
				end.routes.any {
					it.trainId == train.trainId && it.entered && section in it.sectionIds && it.toName != standingAt
				}
			}
		val notAtStop =
			outsideOwnRoute.filterNot { train ->
				val perception = perceptions[train.trainId]
				perception != null && standsAtSignal(perception) && perception.signalAheadAspect == Signal.STOP
			}
		val seen =
			notAtStop.map { train ->
				perceptions[train.trainId]?.let {
					"${train.trainId} (v=${it.velocity}, ${it.distanceToSignalAheadMetres} m to " +
						"${it.signalAheadName} at ${it.signalAheadAspect})"
				} ?: "${train.trainId} (no perception)"
			}
		assertThat(seen, name = "trains outside a route they hold, not standing at a signal at STOP").isEmpty()
		assertThat(outsideOwnRoute, name = "trains standing at a signal at STOP").isNotEmpty()
	}

	/** Stopped, with a signal ahead whose stop line its front has reached (clearance plus the stop's tolerance). */
	private fun standsAtSignal(perception: TrainPerceptionReading): Boolean =
		perception.velocity == 0.0 &&
			perception.signalAheadName != null &&
			perception.distanceToSignalAheadMetres <= STOP_LINE_CLEARANCE_METRES + STOP_LINE_TOLERANCE_METRES

	/** Clause 4. */
	private fun assertEndedIdle(run: GateRun) {
		assertThat(run.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.DISPATCHER_IDLE)
		assertThat(run.snapshot.endCause, name = "end cause").isNotEqualTo(RunEndCause.DISPATCHER_FAILURE_BOUND)
		assertThat(CleanRunRule.violations(run.snapshot), name = "clean-run violations").isNotEmpty()
		assertThat(run.aggregatorRunPassed, name = "runPassed").isFalse()
	}

	private companion object {
		/** The bound of the `/api/show` read and of the wait for it: a guard against a hang, longer than in production. */
		val SHOW_TIMEOUT: Duration = Duration.ofSeconds(HANG_GUARD_SECONDS)

		/** The first dropped `/api/chat` request (open point 1, qa-engineer): see the PR for the choice. */
		const val K_CHAT_REQUEST = 17

		/** Simulated seconds of the idle-work trigger: short, so the run ends soon after the drop; no sleep. */
		const val SHORT_IDLE_BOUND = 30.0
		const val END_TIME = 600.0

		/**
		 * The clearance short of a signal at STOP at which the engine stops a train's front (the stop line the
		 * engine's braking law aims at, `Engine.clearanceStopLineDistance`; `Train.SEMAPHORE_STOP_CLEARANCE_METERS`,
		 * internal to `:core`).
		 */
		const val STOP_LINE_CLEARANCE_METRES = 1.0

		/** How far short of the stop line a stopped front may still stand (the braking law ends asymptotically). */
		const val STOP_LINE_TOLERANCE_METRES = 0.5

		/** The first line of every non-empty skipped-trains note, taken from the note's own rendering. */
		val NOTE_HEADER: String =
			SkippedTrainsNote()
				.apply { recordCycle(setOf("any train"), silent = false) }
				.renderPromptBlock()
				.lineSequence()
				.first()

		/** [text] as it appears inside a JSON string of the request body. */
		fun jsonEscaped(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
	}
}
