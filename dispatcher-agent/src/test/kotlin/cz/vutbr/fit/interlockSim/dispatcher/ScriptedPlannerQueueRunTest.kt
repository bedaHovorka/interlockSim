/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.all
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.cause
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import assertk.assertions.isZero
import assertk.assertions.messageContains
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ScriptedQueueRun
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ScriptedWiring
import cz.vutbr.fit.interlockSim.dispatcher.testutil.runScriptedThroughQueue
import cz.vutbr.fit.interlockSim.dispatcher.testutil.wireScriptedThroughQueue
import cz.vutbr.fit.interlockSim.exceptions.DispatcherIdleException
import cz.vutbr.fit.interlockSim.exceptions.MainProcessFailedException
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.testutil.ScriptedCommand
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.ScriptedRailwayOutcome
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * The scripted high-level command source of Issue #1479 fed into the applier's translator and the low-level
 * queue through the test adapter [runScriptedThroughQueue], on `shuntingLoop` (`vyhybna.xml`).
 *
 * The adapter runs inline on the simulation thread (O = N = D, ADR part 1 §3.4 of #1474): it posts
 * the commands of a tick with author `LLM` and drains them through [DispatchDecisionApplier] in the
 * same control step, and it records the run's command source as scripted with the script name.
 *
 * @since Issue #1479 (Goal 9B SP5.6)
 */
@DisplayName("ScriptedPlanner through the low-level queue (Issue #1479)")
class ScriptedPlannerQueueRunTest : DispatcherKoinTestBase() {
	private fun run(
		planner: ScriptedPlanner,
		idleBoundSimSeconds: Double = DispatcherRunConfig.DEFAULT_IDLE_BOUND_SIM_SECONDS
	): ScriptedQueueRun =
		runScriptedThroughQueue(
			context = TestFixtures.newShuntingSimulationContext().tracked(),
			planner = planner,
			endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME,
			idleBoundSimSeconds = idleBoundSimSeconds
		)

	@Test
	fun `every scripted command carries author LLM and the run is marked scripted, read back from the run JSON`(
		@TempDir dir: Path
	) {
		val run = run(ScriptedPlannerScripts.shuntingLoopTwoTrains())
		val store = DefaultRunSnapshotStore(dir)
		store.write(run.snapshot)

		val read = store.readAll(dir).single()

		assertThat(read).all {
			prop(DispatcherRunSnapshot::commandSource)
				.isEqualTo(CommandSource(CommandSourceKind.SCRIPTED, ScriptedPlannerScripts.SHUNTING_LOOP_TWO_TRAINS))
			// Six scripted commands, all applied and all LLM; no other author acted.
			prop(DispatcherRunSnapshot::actionsByAuthor)
				.transform { byAuthor -> byAuthor.filterValues { it != 0L } }
				.isEqualTo(mapOf(ActionAuthor.LLM.name to SCRIPTED_COMMANDS))
			prop(DispatcherRunSnapshot::unattributedApplies).isZero()
			// The run end records the measured railway outcome, and it survives the JSON round trip.
			prop(DispatcherRunSnapshot::railwayOutcome).all {
				prop(RailwayOutcome::trainsExited).isEqualTo(2L)
				prop(RailwayOutcome::blockTransitions).isEqualTo(4L)
			}
		}
		assertThat(CleanRunRule.violations(read)).isEmpty()
		assertThat(run.railwayOutcome.trainsExited).isEqualTo(2)
	}

	@Test
	fun `silent mode on shuntingLoop is ended by the idle-work watchdog and counts every silent cycle by cause`() {
		val run = run(ScriptedPlanner.silent(SILENT_SCRIPT), idleBoundSimSeconds = SHORT_IDLE_BOUND)

		// Issue #1485 converts the former STARVED assertion: the idle-work trigger ends a silent run with its
		// own end cause, a failed run.
		assertThat(run.snapshot.endCause, name = "end cause of a silent run").isEqualTo(RunEndCause.DISPATCHER_IDLE)
		assertThat(run.runEndTime, name = "run end time").isNotNull().isLessThan(SHUNTING_LOOP_END_TIME_SECONDS)
		// The trains stood at their entry signals: queued, none admitted.
		assertThat(run.loop.getLatestObservation().queuedTrains, name = "queued trains").isNotEmpty()
		assertThat(run.loop.getMaxConcurrentTrains(), name = "trains ever admitted at once").isZero()
		assertThat(run.loop.getApprovedTrains()).isEmpty()
		assertThat(run.controlTicks, name = "control ticks").isGreaterThan(0L)
		// A scripted silence is an explicit decision to do nothing: an LLM no_op cycle.
		assertThat(run.snapshot.silentCyclesByCause).isEqualTo(
			SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).associate { it.name to 0L } +
				(SilentCycleCause.NO_OP.name to run.controlTicks)
		)
		assertThat(run.snapshot.totalTicks).isEqualTo(run.controlTicks)
		assertThat(run.snapshot.commandSource).isEqualTo(CommandSource(CommandSourceKind.SCRIPTED, SILENT_SCRIPT))
		// The watchdog's stop is the WATCHDOG author's one act, so a silent run is not clean for two reasons.
		assertThat(run.snapshot.countedAutomatics?.get(CountedAutomatic.WATCHDOG_STOP.name), name = "C14 row")
			.isEqualTo(1L)
		assertThat(
			run.snapshot.actionsByAuthor
				.filterValues { it != 0L },
			name = "recorded actions"
		).isEqualTo(mapOf(ActionAuthor.WATCHDOG.name to 1L))
		assertThat(CleanRunRule.violations(run.snapshot), name = "why a silent run is not clean")
			.isEqualTo(listOf(CleanRunRule.Violation.NOT_NATURAL_COMPLETION, CleanRunRule.Violation.COUNTED_AUTHOR_ACTED))
	}

	@Test
	fun `two silent runs are ended by the idle-work watchdog at the same simulated time`() {
		val first = run(ScriptedPlanner.silent(SILENT_SCRIPT), idleBoundSimSeconds = SHORT_IDLE_BOUND)
		val second = run(ScriptedPlanner.silent(SILENT_SCRIPT), idleBoundSimSeconds = SHORT_IDLE_BOUND)

		assertThat(second.runEndTime, name = "second run end time").isNotNull().isEqualTo(first.runEndTime)
		assertThat(second.snapshot.endCause).isEqualTo(RunEndCause.DISPATCHER_IDLE)
	}

	@Test
	fun `a second run on the same context and the same idle clock is ended by the idle-work watchdog too`() {
		// Defensive pin (#1485): no production path reruns a context today, but should one clock outlive a run,
		// the next run must still be stopped.
		// A loop cannot run twice (its LoopProcess stays terminated), so the second run wires a fresh loop around
		// the clock of the first.
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		val first = wire(context)
		val second = wire(context, first.watchdog)

		listOf(first, second).forEachIndexed { index, wiring ->
			context.setMainProcess(wiring.loop)
			assertFailure { context.run() }.isInstanceOf(DispatcherIdleException::class)
			// Loop state such as the queue carries over between runs, so only the window is pinned.
			assertThat(context.lastRunEndTime, name = "end time of run ${index + 1}")
				.isNotNull()
				.all {
					isGreaterThan(SHORT_IDLE_BOUND)
					isLessThan(SHUNTING_LOOP_END_TIME_SECONDS)
				}
		}
	}

	private fun wire(
		context: DefaultSimulationContext,
		watchdog: IdleWorkWatchdog? = null
	): ScriptedWiring =
		wireScriptedThroughQueue(
			context = context,
			planner = ScriptedPlanner.silent(SILENT_SCRIPT),
			endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME,
			idleBoundSimSeconds = SHORT_IDLE_BOUND,
			watchdog = watchdog ?: IdleWorkWatchdog(SHORT_IDLE_BOUND)
		)

	@Test
	fun `a silent run under the default idle bound runs to its end time and is STARVED`() {
		// The default bound (300 s) is longer than the 120 s scripted horizon, so the trigger never fires here
		// (ruling R2); the run end then mirrors production (#930, DispatcherRunSummaries.starvationAdjusted).
		val run = run(ScriptedPlanner.silent(SILENT_SCRIPT))

		assertThat(run.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.STARVED)
		assertThat(run.snapshot.countedAutomatics?.get(CountedAutomatic.WATCHDOG_STOP.name), name = "C14 row")
			.isEqualTo(0L)
		assertThat(CleanRunRule.violations(run.snapshot), name = "why a silent run is not clean")
			.isEqualTo(listOf(CleanRunRule.Violation.NOT_NATURAL_COMPLETION))
	}

	@Test
	fun `a reservation the script lets expire is counted under EXPIRY and makes the run not clean`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		val inOuts = context.getInOuts()
		// A route granted to a train that never exists: nothing enters or cancels it, so the loop's own
		// expiry tick releases it once its 60 s TTL has passed, well before the end time.
		val planted =
			context.getRoutingServices().getPathReservationService().reservePath(
				PHANTOM_TRAIN,
				context.toDynamic(inOuts.single { it.name == "A" }),
				context.toDynamic(inOuts.single { it.name == "B" })
			)
		assertThat(planted, name = "planted route").isInstanceOf(PathReservationService.ReservationResult.Success::class)

		val snapshot =
			runScriptedThroughQueue(
				context = context,
				planner = ScriptedPlanner.silent(EXPIRY_SCRIPT),
				endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME,
				// Issue #1584: the twin's sweeper would release this phantom owner's route on sight (row C6) before
				// its TTL; left out here so the test isolates the kernel's expiry (row C1).
				wireSweeper = false
			).snapshot

		assertThat(snapshot.countedAutomatics?.get(CountedAutomatic.EXPIRY_WHOLE_HOLDING.name), name = "C1 row")
			.isEqualTo(1L)
		assertThat(snapshot.actionsByAuthor[ActionAuthor.EXPIRY.name], name = "EXPIRY actions").isEqualTo(1L)
		assertThat(snapshot.railwayOutcome.expiredHoldingCount, name = "expired holdings").isEqualTo(1L)
		// No train exited, so the run is STARVED as well (#930); the expiry is its own violation.
		assertThat(CleanRunRule.violations(snapshot)).isEqualTo(
			listOf(CleanRunRule.Violation.NOT_NATURAL_COMPLETION, CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
		)
	}

	@Test
	fun `the twin's wired sweeper releases a phantom owner's route on sight, counted under ORPHAN_SWEEP`() {
		// Issue #1584: the twin wires the LLM arm's OrphanReservationSweeper, so the route of a train that never
		// exists is released by the sweeper's phantom branch (row C6) at the first sweep, before its TTL (row C1).
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		val inOuts = context.getInOuts()
		context.getRoutingServices().getPathReservationService().reservePath(
			PHANTOM_TRAIN,
			context.toDynamic(inOuts.single { it.name == "A" }),
			context.toDynamic(inOuts.single { it.name == "B" })
		)

		val run =
			runScriptedThroughQueue(
				context = context,
				planner = ScriptedPlanner.silent(EXPIRY_SCRIPT),
				endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME
			)

		assertThat(run.sweeper?.phantomActCount, name = "phantom acts").isEqualTo(1)
		assertThat(run.snapshot.countedAutomatics?.get(CountedAutomatic.SWEEP_PHANTOM.name), name = "C6 row")
			.isEqualTo(1L)
		assertThat(run.snapshot.countedAutomatics?.get(CountedAutomatic.EXPIRY_WHOLE_HOLDING.name), name = "C1 row")
			.isEqualTo(0L)
		assertThat(run.snapshot.actionsByAuthor[ActionAuthor.ORPHAN_SWEEP.name], name = "ORPHAN_SWEEP actions")
			.isEqualTo(1L)
	}

	@Test
	@Tag("integration-test")
	fun `the fixed list on shuntingLoop gives equal railway outcomes over ten runs`() {
		val outcomes = (1..RUNS).map { run(ScriptedPlannerScripts.shuntingLoopTwoTrains()).railwayOutcome }

		assertThat(outcomes.toSet(), name = "distinct railway outcomes of $RUNS runs").isEqualTo(
			setOf(
				ScriptedRailwayOutcome(
					trainsEntered = 3,
					trainsExited = 2,
					blockTransitions = 4,
					endClassification = RunEndClassification.NATURAL_COMPLETION
				)
			)
		)
		// The end cause the adapter persists follows the run-end classification.
		assertThat(run(ScriptedPlannerScripts.shuntingLoopTwoTrains()).snapshot.endCause)
			.isEqualTo(RunEndCause.NATURAL_COMPLETION)
	}

	// ── Correlation by reference: a repeated command reference (PR #1522 review) ──

	@Test
	fun `a rule-driven script that repeats one command reference fails the run loudly`() {
		val planner =
			ScriptedPlanner.ruleDriven("repeated-reference") { observation, trains ->
				if (observation.tick == ADMISSION_TICK) {
					HighLevelCommand.ApproveTrain(trains.nameOf(1)).let { listOf(it, it) }
				} else {
					emptyList()
				}
			}

		assertFailure { run(planner) }
			.isInstanceOf(MainProcessFailedException::class)
			.cause()
			.isNotNull()
			.messageContains("same ApproveTrain instance more than once at tick $ADMISSION_TICK")
	}

	@Test
	fun `a repeated NoOp is not a repeated command`() {
		val noOp = HighLevelCommand.NoOp()
		val noOpTwice = listOf(noOp, noOp)
		val run = run(ScriptedPlanner.ruleDriven("no-op-twice") { _, _ -> noOpTwice })

		assertThat(run.snapshot.unattributedApplies, name = "unattributed actions").isZero()
		assertThat(run.snapshot.silentCyclesByCause?.get(SilentCycleCause.NO_OP.name), name = "no_op cycles")
			.isEqualTo(run.controlTicks)
	}

	@Test
	fun `equal but distinct commands are both attributed to LLM`() {
		val planner =
			ScriptedPlanner.ruleDriven("equal-distinct") { observation, trains ->
				if (observation.tick == ADMISSION_TICK) {
					// Two instances with equal values: the second is refused or a no-op, but attributed.
					listOf(HighLevelCommand.ApproveTrain(trains.nameOf(1)), HighLevelCommand.ApproveTrain(trains.nameOf(1)))
				} else {
					emptyList()
				}
			}

		val run = run(planner)

		assertThat(run.snapshot.unattributedApplies, name = "unattributed actions").isZero()
		assertThat(run.snapshot.actionsByAuthor[ActionAuthor.LLM.name], name = "LLM actions").isEqualTo(2L)
	}

	// ── Generation ordinals: a command for a train not yet generated (PR #1522 review) ──

	@Test
	fun `a fixed-list command for a train not yet generated fails the run loudly`() {
		val planner =
			ScriptedPlanner.fixedList(
				"too-early",
				mapOf(ADMISSION_TICK to listOf(ScriptedCommand.ApproveTrain(LATE_ORDINAL)))
			)

		assertFailure { run(planner) }
			.isInstanceOf(MainProcessFailedException::class)
			.cause()
			.isNotNull()
			.messageContains("Train number $LATE_ORDINAL has not been generated yet")
	}

	// ── A tick of only NoOp is an explicit no_op (PR #1522 review) ─────────────────

	@Test
	fun `a rule-driven script of only NoOp is counted as no_op silent cycles`() {
		val run = run(ScriptedPlanner.ruleDriven("explicit-no-op") { _, _ -> listOf(HighLevelCommand.NoOp()) })

		assertThat(run.snapshot.silentCyclesByCause?.get(SilentCycleCause.NO_OP.name), name = "no_op cycles")
			.isEqualTo(run.controlTicks)
		assertThat(run.snapshot.ticksByOutcome[TickOutcome.LLM_ACTIONS.name], name = "action ticks").isEqualTo(0L)
		assertThat(
			run.snapshot.actionsByAuthor.values
				.sum(),
			name = "recorded actions"
		).isZero()
		assertThat(run.snapshot.unattributedApplies, name = "unattributed actions").isZero()
	}

	// ── A produced emergency command goes to the emergency channel, the run carries on (Issues #1480, #1484) ──

	@Test
	fun `an emergency cancel_route on a live route is carried out on the emergency channel and the run carries on`() {
		// The script admits its train, sets the entry route, and as soon as a route is live writes
		// cancel_route(emergency = true) against its id. Before #1484 the translation refused it DROPPED_INVALID
		// (the run had to carry on, never die on a missing commit). Since #1484 it is an EmergencyCancel on the arm's
		// emergency channel: carried out at the drain, no DROPPED_INVALID refusal, and the run still carries on.
		var approved = false
		var emergencyWritten = false
		val planner =
			ScriptedPlanner.ruleDriven("emergency-cancel") { observation, trains ->
				val commands = mutableListOf<HighLevelCommand>()
				when {
					emergencyWritten -> {
						Unit
					}

					!approved -> {
						if (trains.count >= 1) {
							approved = true
							commands += HighLevelCommand.ApproveTrain(trains.nameOf(1))
						}
					}

					observation.snapshot.routes.isEmpty() -> {
						commands += HighLevelCommand.ReservePath(trains.nameOf(1), "zB", "doA1")
					}

					else -> {
						emergencyWritten = true
						val liveRouteId =
							observation.snapshot.routes
								.first()
								.routeId
						commands += HighLevelCommand.CancelRoute(liveRouteId, emergency = true)
					}
				}
				commands
			}

		val run = run(planner)

		val droppedRefusals =
			run.snapshot.denials
				.orEmpty()
				.count { it.code == DenialCode.DROPPED_INVALID.name }

		assertThat(droppedRefusals, name = "no DROPPED_INVALID: the emergency channel carried the cancel out").isZero()
		assertThat(emergencyWritten, name = "the emergency cancel was written").isTrue()
		assertThat(run.snapshot.endCause, name = "the run ended, no crash").isNotNull()
		assertThat(run.controlTicks, name = "control ticks ran").isGreaterThan(0)
	}

	private companion object {
		const val SILENT_SCRIPT = "silent"

		/** A short idle bound (simulated seconds), well inside the scripted horizon. */
		const val SHORT_IDLE_BOUND = 20.0
		val SHUNTING_LOOP_END_TIME_SECONDS = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME.toDouble()
		const val EXPIRY_SCRIPT = "lets-a-route-expire"

		/** A train name the generator never produces. */
		const val PHANTOM_TRAIN = "Phantom"

		/** The tick at which [ScriptedPlannerScripts.shuntingLoopTwoTrains] admits its first train. */
		const val ADMISSION_TICK = 2L

		/** A generation ordinal no train has reached by [ADMISSION_TICK]. */
		const val LATE_ORDINAL = 5
		const val RUNS = 10

		/** Commands of [ScriptedPlannerScripts.shuntingLoopTwoTrains]: two approvals, four path reservations. */
		const val SCRIPTED_COMMANDS = 6L
	}
}
