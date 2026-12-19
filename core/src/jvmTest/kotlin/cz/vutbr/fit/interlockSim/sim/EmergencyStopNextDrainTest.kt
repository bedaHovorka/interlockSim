/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import kotlin.test.Test

/**
 * `EmergencyStopNextDrainTest` (command-model ADR part 1 named tests, R8; Issue #1484): a `cancel_route` with
 * `emergency` goes to the emergency channel and is carried out at the next drain. On an inline arm the translation
 * and the drain are the same control step, so P = N = D. On `shuntingLoop` (`vyhybna.xml`) with the two-train script,
 * the first train's route `zB -> doA1` is set at tick 3; at tick [CANCEL_TICK] the source cancels it with `emergency`,
 * reading its id from the tick's snapshot. At that drain `zB` is at STOP and latched.
 */
@Tag("integration-test")
class EmergencyStopNextDrainTest : CommonKoinTestBase() {
	@Test
	fun `an emergency cancel posted by the cycle is carried out at its drain and stops the start signal`() {
		val context: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME)
		val planner = ScriptedPlannerScripts.shuntingLoopTwoTrains()
		val zB = context.cellsOfType<DynamicRailSemaphore>().single { it.name == "zB" }
		var emergency: CommandCommit? = null
		var zbAfterDrain: Signal? = null
		val source =
			HighLevelCommandSource { observation ->
				val scripted = planner.commandsAt(observation)
				if (observation.tick != CANCEL_TICK) return@HighLevelCommandSource scripted
				val route =
					observation.snapshot.routes.single { it.fromName == "zB" && it.trainId == planner.generatedTrains.nameOf(1) }
				scripted + HighLevelCommand.CancelRoute(route.routeId, emergency = true)
			}
		wireInlineCommandSource(context, loop, source, buildRouteTable(context)) { commit ->
			if (commit.command is LowLevelCommand.EmergencyCancel) {
				emergency = commit
				zbAfterDrain = zB.signal
			}
		}
		context.setMainProcess(loop)
		context.run()

		val commit = checkNotNull(emergency) { "the emergency cancel was not drained" }
		assertThat(commit.emergencyPostedTick).isNotNull().isEqualTo(CANCEL_TICK)
		assertThat(commit.drainTick, name = "D").isEqualTo(CANCEL_TICK)
		assertThat(commit.snapshotTick, name = "N").isEqualTo(CANCEL_TICK)
		assertThat(commit.result).isInstanceOf<CommitResult.RouteReleased>()
		assertThat(zbAfterDrain, name = "zB at the drain").isEqualTo(Signal.STOP)
	}

	private companion object {
		const val CANCEL_TICK = 4L
	}
}
