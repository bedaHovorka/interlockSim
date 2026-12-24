/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedCommand
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.scriptedRailwayOutcome
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The scripted inline twin holds a train through the train-lifecycle port (Issue #1483, review finding I3):
 * [wireInlineCommandSource] installs the hold port on the same actuator and registers it as the loop's hold
 * evaluator, as [wireSynchronousDispatcher] does.
 *
 * On `shuntingLoop` (`vyhybna.xml`) with the #1471 route table, the fixed two-train list is shifted so that the
 * first train runs while the second waits queued at `A` (trains are generated about 25 control steps apart).
 * At [HOLD_TICK] the first train, approaching `zB` with its route `zB -> doA1` set, is held for the second
 * until that one clears `doB2`; [RELEASE_AFTER_TICKS] control steps later the script releases the hold.
 */
class ScriptedHoldInlineTest : CommonKoinTestBase() {
	private class Observed {
		var holdTick: Long? = null
		var holdResult: CommitResult? = null
		var holdSignal: DynamicRailSemaphore? = null
		var aspectAfterHold: Signal? = null
		var heldAfterHold: Boolean = false
		var releaseResult: CommitResult? = null
		var aspectAfterRelease: Signal? = null
		var heldAfterRelease: Boolean = true
	}

	@Test
	fun `a scripted hold_train is held at STOP and release_hold clears the signal for the set route`() {
		val context: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME)
		val planner =
			ScriptedPlanner.fixedList(
				"shuntingLoop-two-trains-with-a-hold",
				mapOf(
					26L to listOf(ScriptedCommand.ApproveTrain(1)),
					27L to listOf(ScriptedCommand.ReservePath(1, "zB", "doA1")),
					36L to listOf(ScriptedCommand.ReservePath(1, "doA1", "A")),
					50L to listOf(ScriptedCommand.ApproveTrain(2)),
					51L to listOf(ScriptedCommand.ReservePath(2, "zA", "doB1")),
					55L to listOf(ScriptedCommand.ReservePath(2, "doB1", "B"))
				)
			)
		val seen = Observed()
		val source =
			HighLevelCommandSource { observation ->
				val scripted = planner.commandsAt(observation)
				val hold = seen.holdTick
				when {
					observation.tick == HOLD_TICK -> {
						seen.holdTick = observation.tick
						val first = planner.generatedTrains.nameOf(1)
						scripted + HighLevelCommand.HoldTrain(first, forTrain = planner.generatedTrains.nameOf(2), clearOf = "doB2")
					}
					hold != null && observation.tick == hold + RELEASE_AFTER_TICKS ->
						scripted + HighLevelCommand.ReleaseHold(planner.generatedTrains.nameOf(1))
					else -> scripted
				}
			}
		wireInlineCommandSource(context, loop, source, routeTable = RouteTableBuilder.build(context)) { commit ->
			val port = loop.holdEvaluator as? DefaultTrainLifecyclePort
			when (val command = commit.command) {
				is LowLevelCommand.Hold -> {
					seen.holdResult = commit.result
					seen.holdSignal =
						loop.getApprovedTrains().single { it.name == command.train }.nextSemaphore()
							as? DynamicRailSemaphore
					seen.aspectAfterHold = seen.holdSignal?.signal
					seen.heldAfterHold = port?.isHeld(command.train) == true
				}
				is LowLevelCommand.ReleaseHold -> {
					seen.releaseResult = commit.result
					seen.aspectAfterRelease = seen.holdSignal?.signal
					seen.heldAfterRelease = port?.isHeld(command.train) != false
				}
				else -> Unit
			}
		}
		context.setMainProcess(loop)
		context.run()

		assertThat(seen.holdResult, name = "the hold commits through the port").isEqualTo(CommitResult.Held)
		assertThat(seen.holdSignal?.name, name = "the hold signal").isEqualTo("zB")
		assertThat(seen.aspectAfterHold, name = "the hold signal at the hold").isEqualTo(Signal.STOP)
		assertThat(seen.heldAfterHold, name = "held after the hold").isTrue()
		assertThat(seen.releaseResult, name = "the release commits").isEqualTo(CommitResult.Done)
		assertThat(seen.heldAfterRelease, name = "held after the release").isFalse()
		assertThat(seen.aspectAfterRelease?.isAllowing(), name = "cleared again for the route set through it")
			.isEqualTo(true)
		val outcome = context.scriptedRailwayOutcome()
		assertThat(outcome.trainsExited, name = "both trains still run out").isEqualTo(2)
		assertThat(outcome.endClassification).isEqualTo(RunEndClassification.NATURAL_COMPLETION)
	}

	private companion object {
		/** The hold's tick: the first train has its route `zB -> doA1` since tick 27, the second is queued. */
		const val HOLD_TICK = 28L

		/** Control steps between the hold and its release. */
		const val RELEASE_AFTER_TICKS = 3L
	}
}
