/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issue #1976: a normal wait is no open work of the dispatcher.
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isBetween
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.SimulationProcessFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ScriptedQueueRun
import cz.vutbr.fit.interlockSim.dispatcher.testutil.wireScriptedThroughQueue
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.PlannedArrivals
import cz.vutbr.fit.interlockSim.sim.PlannedEntry
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedCommand
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext

/**
 * The idle-work trigger (#1485) and a normal wait (Issue #1976), on the scripted twin of an LLM run. The station is
 * `vyhybna.xml` with a long entry block at A. Train 1 comes from A and crosses that block; train 2 comes from B and
 * waits at `doA1` on `k1` until train 1 has left the block. There is no command that helps train 2, so a silent
 * dispatcher is right; the run ends [RunEndCause.DISPATCHER_IDLE] only when some other train needs a command.
 *
 * The idle bound is below the 180 s after which a standstill ends a run, so the two stops cannot be mixed up.
 */
@DisplayName("Idle-work trigger and a normal wait (Issue #1976)")
class NormalWaitNotStoppedByIdleWatchdogTest : DispatcherKoinTestBase() {
	private fun run(
		entryBlockMetres: Double,
		planner: ScriptedPlanner,
		trains: List<PlannedEntry>,
		capacity: Int = 2
	): ScriptedQueueRun {
		val xml = NetworkResources.vyhybnaWithEntryBlockA(entryBlockMetres)
		val processes: SimulationProcessFactory = GlobalContext.get().get()
		val context = CommonTestFixtures.parseSimulationContext(xml, processes).tracked()
		return wireScriptedThroughQueue(
			context = context,
			planner = planner,
			endTime = END_TIME,
			idleBoundSimSeconds = IDLE_BOUND,
			plannedArrivals = PlannedArrivals { trains },
			maxConcurrentTrains = capacity
		).run()
	}

	@Test
	fun `a dispatcher that is silent during a long normal wait is not idle`() {
		// Silent while train 1 moves: no command can help train 2 then. Else it sets what the rule-based arm sets.
		val rule = RuleBasedDispatcher(maxConcurrentTrains = 2)
		var lastCommandAt = 0.0
		var longestSilence = 0.0
		val planner =
			ScriptedPlanner.ruleDriven("silent while train 1 moves") { observation, trains ->
				val now = observation.snapshot.simTime
				val first = FIRST_TWO_TRAINS[observation.tick].orEmpty().map { it.resolve(trains) }
				val commands =
					when {
						first.isNotEmpty() -> first
						observation.tick <= LAST_FIXED_TICK || observation.isMoving(trains.nameOf(1)) -> emptyList()
						else -> rule.decide(observation.forTheRule()).filter { it !is HighLevelCommand.NoOp }
					}
				if (commands.isNotEmpty()) {
					longestSilence = maxOf(longestSilence, now - lastCommandAt)
					lastCommandAt = now
				}
				commands
			}

		val run = run(LONG_BLOCK, planner, listOf(FROM_A, FROM_B))

		assertThat(longestSilence, name = "longest time without a command").isGreaterThan(IDLE_BOUND + CONTROL_STEP)
		assertThat(run.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(run.railwayOutcome.trainsExited, name = "trains that left").isEqualTo(2)
	}

	@Test
	fun `run A - a free exit that is not set ends the run beside a normal wait`() {
		// Train 1 (A to B) runs to doB2 and stands there: its exit to B is free, and nobody sets it. Train 3 (B to A)
		// waits at doA1 on k1, first for train 1 and then for train 2 (A to B) on the long entry block: a normal wait.
		var firstAtExit: Double? = null
		var thirdWaits = false
		var trackSet = false
		val planner =
			ScriptedPlanner.ruleDriven("forgets the exit of train 1") { observation, trains ->
				val fixed = NEGLECTED_EXIT_TRAINS[observation.tick].orEmpty().map { it.resolve(trains) }
				val first = if (trains.count > 0) trains.nameOf(1) else null
				val firstStands = first != null && observation.tick > LAST_FIXED_TICK && observation.isStanding(first)
				when {
					fixed.isNotEmpty() -> {
						fixed
					}

					firstStands && !trackSet -> {
						trackSet = true
						listOf(HighLevelCommand.ReservePath(first, "zA", "doB2"))
					}

					else -> {
						if (firstStands && firstAtExit == null && observation.isMoving(trains.nameOf(SECOND_FROM_A.number))) {
							firstAtExit = observation.snapshot.simTime
							thirdWaits = observation.isStanding(trains.nameOf(THIRD_TO_A.number))
						}
						emptyList()
					}
				}
			}

		val run = run(EXIT_BLOCK, planner, listOf(FROM_A, SECOND_FROM_A, THIRD_TO_A), capacity = 3)

		assertThat(thirdWaits, name = "train 3 waits while train 2 runs").isTrue()
		assertIdle(run, from = checkNotNull(firstAtExit) + IDLE_BOUND - CONTROL_STEP)
	}

	@Test
	fun `run B - the train ahead stops for good and ends the normal wait`() {
		// Train 1 stops at zA: k2 is free, and nobody sets its route.
		val run = run(MEDIUM_BLOCK, ScriptedPlanner.fixedList("stops train 1", FIRST_TWO_TRAINS), listOf(FROM_A, FROM_B))

		// Not before train 1 has crossed its entry block: until then the wait was normal.
		assertIdle(run, from = MEDIUM_BLOCK / MAX_SPEED + IDLE_BOUND)
	}

	/**
	 * The trigger counts the station capacity only: a dispatcher that keeps the last free track for an opposing train
	 * is right to let train 3 wait, and is stopped too. `DISPATCHER_IDLE` says "no command given", not "wrong decision".
	 */
	@Test
	fun `a silent dispatcher is idle while a queued train could enter beside a normal wait`() {
		val planner = ScriptedPlanner.fixedList("forgets the third train", FIRST_TWO_TRAINS)

		val run = run(LONG_BLOCK, planner, listOf(FROM_A, FROM_B, SECOND_FROM_B), capacity = 3)

		assertIdle(run, from = SECOND_FROM_B.entrySecond + IDLE_BOUND)
	}

	/** The run ended by the idle-work trigger, at [from] or soon after it. */
	private fun assertIdle(
		run: ScriptedQueueRun,
		from: Double
	) {
		assertThat(run.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.DISPATCHER_IDLE)
		assertThat(run.runEndTime, name = "run end").isNotNull().isBetween(from, from + SLACK)
	}

	private fun DispatchLoopSnapshot.isMoving(train: String): Boolean =
		snapshot.trainPositions.any { it.trainId == train && it.velocity > 0.0 }

	private fun DispatchLoopSnapshot.isStanding(train: String): Boolean =
		snapshot.trainPositions.any { it.trainId == train && it.velocity == 0.0 && it.frontSectionName != null }

	private fun DispatchLoopSnapshot.forTheRule(): DispatchObservation =
		DispatchObservation(snapshot, queuedTrains, innerBlockInputs, outerBlockInputs)

	private companion object {
		const val LONG_BLOCK = 4000.0
		const val MEDIUM_BLOCK = 300.0
		const val MAX_SPEED = 24.0
		const val END_TIME = 2000L
		const val IDLE_BOUND = 100.0
		const val CONTROL_STEP = 2.0

		/** For acceleration, braking and the way to the signal. */
		const val SLACK = 60.0

		const val EXIT_BLOCK = 1500.0

		/** Train 1 runs by then. */
		const val LAST_FIXED_TICK = 10L

		val FROM_A = entry(number = 1, from = "A", to = "B", second = 0.0)
		val FROM_B = entry(number = 2, from = "B", to = "A", second = 1.0)
		val SECOND_FROM_B = entry(number = 3, from = "B", to = "A", second = 40.0)

		val SECOND_FROM_A = entry(number = 2, from = "A", to = "B", second = 1.0)
		val THIRD_TO_A = entry(number = 3, from = "B", to = "A", second = 2.0)

		/** Admits the trains of run A, and lets train 3 run to `doA1`. */
		val NEGLECTED_EXIT_TRAINS: Map<Long, List<ScriptedCommand>> =
			mapOf(
				3L to listOf(ScriptedCommand.ApproveTrain(1), ScriptedCommand.ApproveTrain(2), ScriptedCommand.ApproveTrain(3)),
				4L to listOf(ScriptedCommand.ReservePath(3, "zB", "doA1"))
			)

		/** Admits train 1 and train 2, and lets train 2 run to `doA1`. */
		val FIRST_TWO_TRAINS: Map<Long, List<ScriptedCommand>> =
			mapOf(
				3L to listOf(ScriptedCommand.ApproveTrain(1), ScriptedCommand.ApproveTrain(2)),
				4L to listOf(ScriptedCommand.ReservePath(2, "zB", "doA1"))
			)

		fun entry(
			number: Int,
			from: String,
			to: String,
			second: Double
		) = PlannedEntry(number, from, to, entrySecond = second, plannedDepartureSecond = second, length = 40.0)
	}
}
