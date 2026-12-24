/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireInlineCommandSource
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.wireLaggedCommandSource
import cz.vutbr.fit.interlockSim.util.cellsOfType
import kotlin.test.Test

/**
 * Issue #1582: [armCommandExecution] builds an arm's [NetworkCommandExecutor] and its hold port
 * ([DefaultTrainLifecyclePort]) together: the hold port is installed as the loop's hold evaluator, the executor
 * holds through that same port, and it reads the switch conditions of the context (a free switch is thrown, not
 * refused). Every inline arm of `:core` and `:core-test` is built through it, so each has a hold port the loop
 * evaluates.
 */
class ArmCommandExecutionTest : CommonKoinTestBase() {
	private fun wiredLoop(): Pair<DefaultSimulationContext, ShuntingLoop> {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true)
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		return context to loop
	}

	private fun executionOn(
		context: DefaultSimulationContext,
		loop: ShuntingLoop
	): ArmCommandExecution =
		armCommandExecution(
			env = context,
			routeTable = RouteTable.EMPTY,
			actuator = DefaultNetworkActuatorPort(env = context),
			loop =
				ArmLoopHooks(
					admitTrain = loop::approveQueuedTrain,
					approvedTrains = loop::getApprovedTrains,
					snapshotSource = loop::latestDispatchLoopSnapshot,
					installHoldEvaluator = { loop.holdEvaluator = it }
				),
			idleWatchdogStepArmed = false
		)

	@Test
	fun `the factory installs its hold port as the loop's hold evaluator`() {
		val (context, loop) = wiredLoop()

		val execution = executionOn(context, loop)

		assertThat(loop.holdEvaluator, name = "hold evaluator").isSameInstanceAs(execution.holdPort)
	}

	@Test
	fun `the executor holds through the factory's hold port`() {
		val (context, loop) = wiredLoop()
		val execution = executionOn(context, loop)
		val hold = LowLevelCommand.Hold("ghostTrain", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)

		val result = execution.executor.execute(hold, 1L, 1L)

		// With no hold port the result would be NoTrainLifecyclePort; the port refuses an unknown train instead.
		assertThat(result).isInstanceOf<CommitResult.Refused>()
		assertThat((result as CommitResult.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(execution.holdPort.isHeld("ghostTrain")).isFalse()
	}

	@Test
	fun `the executor reads the switch conditions of the context`() {
		val (context, loop) = wiredLoop()
		val execution = executionOn(context, loop)
		val switch = context.getRailWayNetGrid().cellsOfType<DynamicRailSwitch>().first { it.name == "vA" }
		val other = if (switch.conf == RailSwitch.Conf.MAIN) RailSwitch.Conf.BRANCH else RailSwitch.Conf.MAIN

		val result = execution.executor.execute(LowLevelCommand.SetSwitch("vA", other, ActionAuthor.LLM, 0L), 1L, 1L)

		// Without the reader a SetSwitch is refused CONFLICT (fail-closed); a free switch is thrown with it.
		assertThat(result, name = "free switch").isEqualTo(CommitResult.Done)
		assertThat(switch.conf).isEqualTo(other)
	}

	@Test
	fun `every inline arm has a hold port the loop evaluates`() {
		val arms: List<(DefaultSimulationContext, ShuntingLoop) -> Unit> =
			listOf(
				{ context, loop -> wireSynchronousDispatcher(context, loop) },
				{ context, loop -> wireInlineCommandSource(context, loop, { emptyList() }, buildRouteTable(context)) },
				{ context, loop -> wireLaggedCommandSource(context, loop, { emptyList() }, lag = 1) }
			)
		arms.forEachIndexed { index, wire ->
			val (context, loop) = wiredLoop()

			wire(context, loop)

			assertThat(loop.holdEvaluator, name = "hold evaluator of arm $index")
				.isNotNull()
				.isInstanceOf<DefaultTrainLifecyclePort>()
		}
	}
}
