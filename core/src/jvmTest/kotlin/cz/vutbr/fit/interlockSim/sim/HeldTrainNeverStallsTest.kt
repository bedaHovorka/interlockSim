/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isBetween
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.sim.Train.Companion.OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedCommand
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.scriptedRailwayOutcome
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The stall horizon of `Train.waitForPathOrReportStall` is hold-aware (Issue #1580, owner ruling R31; ADR part 2
 * §2.5): while a hold is live on a train, neither the 60 s WARN nor the 180 s `errorStop` runs for it, and after
 * the hold ends both horizons are measured from the later of the wait start and the end of the hold.
 *
 * On `shuntingLoop` (`vyhybna.xml`) with the #1471 route table: the first generated train is admitted at
 * [ADMIT_TICK] and never gets a route, so it waits at its entry InOut for one (the `atOrigin` branch). It is
 * held for a queued train that is never admitted, and the script releases the hold [HELD_TICKS] control steps
 * (240 s) later: longer than the 180 s horizon, shorter than the 300 s hold clock of the arm. Each run ends
 * through the horizon's `errorStop`; the test reads when.
 */
@Tag("integration-test")
class HeldTrainNeverStallsTest : CommonKoinTestBase() {
	private class Run(
		val endTime: Double?,
		val releasedAt: Double?,
		val admittedAt: Double?,
		val classification: RunEndClassification?
	)

	/**
	 * Runs the scenario: train 1 admitted at [ADMIT_TICK] with no route, held at [holdTick] until train 2
	 * (queued, never admitted) clears `doB2`, released [HELD_TICKS] control steps later; never held when
	 * [holdTick] is `null`.
	 */
	private fun run(holdTick: Long?): Run {
		val context: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val script = mapOf(ADMIT_TICK to listOf<ScriptedCommand>(ScriptedCommand.ApproveTrain(1)))
		val planner = ScriptedPlanner.fixedList("held-train-without-route", script)
		val trains = planner.generatedTrains
		val source =
			HighLevelCommandSource { observation ->
				val scripted = planner.commandsAt(observation)
				when {
					holdTick == null -> {
						scripted
					}

					observation.tick == holdTick -> {
						scripted + HighLevelCommand.HoldTrain(trains.nameOf(1), trains.nameOf(2), "doB2")
					}

					observation.tick == holdTick + HELD_TICKS -> {
						scripted + HighLevelCommand.ReleaseHold(trains.nameOf(1))
					}

					else -> {
						scripted
					}
				}
			}
		var releasedAt: Double? = null
		var admittedAt: Double? = null
		var holdResult: CommitResult? = null
		wireInlineCommandSource(context, loop, source, routeTable = RouteTableBuilder.build(context)) { commit ->
			when (commit.command) {
				is LowLevelCommand.Hold -> holdResult = commit.result
				is LowLevelCommand.ReleaseHold -> releasedAt = Process.time()
				is LowLevelCommand.AdmitTrain -> admittedAt = Process.time()
				else -> Unit
			}
		}
		context.setMainProcess(loop)
		context.run()
		if (holdTick != null) assertThat(holdResult, name = "the hold commits").isEqualTo(CommitResult.Held)
		return Run(context.lastRunEndTime, releasedAt, admittedAt, context.scriptedRailwayOutcome().endClassification)
	}

	@Test
	fun `a train held longer than the stall horizon is not stopped and its horizon runs from the hold end`() {
		val run = run(holdTick = HOLD_BEFORE_WARN_TICK)

		val releasedAt = checkNotNull(run.releasedAt) { "the run ended before the hold was released" }
		assertThat(run.endTime, name = "the errorStop: 180 s after the hold end, not after the wait start")
			.isNotNull()
			.isBetween(
				releasedAt + OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS,
				releasedAt + OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS + CONTROL_STEP
			)
		assertThat(run.classification).isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	@Test
	fun `a hold that starts after the WARN restarts both horizons at its end`() {
		val run = run(holdTick = HOLD_AFTER_WARN_TICK)

		val releasedAt = checkNotNull(run.releasedAt) { "the run ended before the hold was released" }
		assertThat(run.endTime, name = "the errorStop: the WARN of the earlier wait does not carry over")
			.isNotNull()
			.isBetween(
				releasedAt + OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS,
				releasedAt + OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS + CONTROL_STEP
			)
	}

	@Test
	fun `the same train unheld still stops 180 s after its wait start`() {
		val run = run(holdTick = null)

		val admittedAt = checkNotNull(run.admittedAt) { "the train was never admitted" }
		assertThat(run.endTime, name = "the errorStop of the unheld train")
			.isNotNull()
			.isBetween(
				admittedAt + OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS,
				admittedAt + OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS + ENTRY_LEEWAY
			)
	}

	private companion object {
		const val END_TIME = 900L

		/** The tick at which the first train is admitted (about t = 50 s); it starts to wait about 18 s later. */
		const val ADMIT_TICK = 26L

		/** A hold before the WARN of the train's wait (t = 58 s; the WARN would come at about t = 128 s). */
		const val HOLD_BEFORE_WARN_TICK = 30L

		/** A hold after the WARN of the train's wait (t = 138 s), before its errorStop (about t = 248 s). */
		const val HOLD_AFTER_WARN_TICK = 70L

		/** Control steps a hold lasts: 240 s, above the 180 s horizon and below the 300 s hold clock. */
		const val HELD_TICKS = 120L

		/** One control step in simulated seconds: the resolution of the release and of the run end. */
		const val CONTROL_STEP = 2.0

		/** Room for the train between its admission and the start of its wait at the entry InOut (about 18 s). */
		const val ENTRY_LEEWAY = 30.0
	}
}
