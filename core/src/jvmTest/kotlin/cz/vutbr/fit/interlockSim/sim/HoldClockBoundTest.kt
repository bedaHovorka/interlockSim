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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isBetween
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.prop
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.exceptions.DispatcherIdleException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedCommand
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.wireLaggedCommandSource
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import kotlin.test.Test

/**
 * A hold has a bound in every arm that has a hold port (Issue #1580, ruling of the traffic-simulation-expert,
 * review round 2): a run has one idle clock. An arm that wraps its control step in `IdleWorkWatchdogStep` is
 * bounded by that step; every other arm gets a hold clock from [armCommandExecution], an [IdleWorkWatchdog]
 * with [IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS], fed at every control step after the holds are evaluated.
 * A hold table that stays non-empty for longer than the bound ends the run with `DISPATCHER_IDLE`; the train
 * stays held.
 *
 * The arms of `:core` and `:core-test` are pinned here; the arms of `ExampleRegistry` in `:desktop-ui`
 * (`OneIdleClockPerArmTest`) and the scripted twin in `:dispatcher-agent`.
 */
@Tag("integration-test")
class HoldClockBoundTest : CommonKoinTestBase() {
	private fun newContext(): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked().also {
			it.getInOuts()
		}

	private fun ShuntingLoop.holdClock(): IdleWorkWatchdog? = (holdEvaluator as DefaultTrainLifecyclePort).holdClock

	@Test
	fun `the synchronous wiring gets a hold clock with the default bound`() {
		val context = newContext()
		val loop = ShuntingLoop(context, END_TIME)
		wireSynchronousDispatcher(context, loop)

		assertThat(loop.holdClock(), name = "the hold clock of wireSynchronousDispatcher")
			.isNotNull()
			.prop(IdleWorkWatchdog::boundSimSeconds)
			.isEqualTo(IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS)
	}

	@Test
	fun `the inline wiring gets a hold clock`() {
		val context = newContext()
		val loop = ShuntingLoop(context, END_TIME)
		wireInlineCommandSource(context, loop, { emptyList() }, buildRouteTable(context))

		assertThat(loop.holdClock(), name = "the hold clock of wireInlineCommandSource").isNotNull()
	}

	@Test
	fun `the lagged seam gets a hold clock`() {
		val context = newContext()
		val loop = ShuntingLoop(context, END_TIME)
		wireLaggedCommandSource(context, loop, { emptyList() }, lag = 1)

		assertThat(loop.holdClock(), name = "the hold clock of wireLaggedCommandSource").isNotNull()
	}

	@Test
	fun `an arm whose control step is the idle-work step gets no hold clock`() {
		val context = newContext()
		val loop = ShuntingLoop(context, END_TIME)
		val execution =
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
				idleWatchdogStepArmed = true
			)

		assertThat(execution.holdPort.holdClock, name = "the hold clock beside the idle-work step").isNull()
	}

	/**
	 * On `shuntingLoop` with the #1471 route table, the first train has its route to `A` and is held at `zB`
	 * until the second train clears `doB2`; the second train stays queued and is never admitted, so the hold
	 * never ends. The held train has a route, so no stall horizon of its own ends the run: the hold clock does,
	 * at the first control step more than the bound after the first step that saw the hold.
	 */
	@Test
	fun `a held train whose other train is queued and never admitted ends the run with DISPATCHER_IDLE`() {
		val context = newContext()
		val loop = ShuntingLoop(context, END_TIME)
		val planner =
			ScriptedPlanner.fixedList(
				"held-for-a-never-admitted-train",
				mapOf(
					26L to listOf(ScriptedCommand.ApproveTrain(1)),
					27L to listOf(ScriptedCommand.ReservePath(1, "zB", "doA1")),
					36L to listOf(ScriptedCommand.ReservePath(1, "doA1", "A"))
				)
			)
		val trains = planner.generatedTrains
		val source =
			HighLevelCommandSource { observation ->
				val scripted = planner.commandsAt(observation)
				if (observation.tick == HOLD_TICK) {
					scripted + HighLevelCommand.HoldTrain(trains.nameOf(1), trains.nameOf(2), "doB2")
				} else {
					scripted
				}
			}
		var heldAt: Double? = null
		var holdSignal: DynamicRailSemaphore? = null
		wireInlineCommandSource(context, loop, source, routeTable = RouteTableBuilder.build(context)) { commit ->
			if (commit.command is LowLevelCommand.Hold && commit.result == CommitResult.Held) heldAt = Process.time()
			val command = commit.command
			if (command is LowLevelCommand.Hold) {
				holdSignal = loop.getApprovedTrains().single { it.name == command.train }.nextSemaphore() as? DynamicRailSemaphore
			}
		}
		// Issue #1580 review: the hold clock fires inside the iteration, before the control step. A console barrier
		// blocks in the control step for a permit that the stopped driver never releases, so no control step may be
		// entered once the run was stopped. Counted here, without any barrier.
		var controlStepsAfterStop = 0
		val wired = checkNotNull(loop.controlStepListener) { "the inline wiring installs a control step" }
		loop.controlStepListener =
			ControlStepListener {
				if (!loop.isSimActive()) controlStepsAfterStop++
				wired.onControlStep()
			}
		context.setMainProcess(loop)

		val ended = assertFailure { context.run() }

		val holdAt = checkNotNull(heldAt) { "the hold never committed" }
		assertThat(controlStepsAfterStop, name = "control steps entered after the hold clock stopped the run")
			.isEqualTo(0)
		ended
			.isInstanceOf(DispatcherIdleException::class)
			.prop(WatchdogStopException::simTime)
			.isBetween(holdAt + IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS, holdAt + BOUND_WITH_STEPS)
		assertThat(holdSignal?.signal, name = "no clock ends a hold: the hold signal still shows STOP at the run end")
			.isEqualTo(Signal.STOP)
	}

	private companion object {
		const val END_TIME = 900L

		/** The first train has its route `zB -> doA1` since tick 27; the second is queued. */
		const val HOLD_TICK = 28L

		/** The bound plus two control steps: the first step that sees the hold, the step that exceeds it. */
		const val BOUND_WITH_STEPS = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS + 4.0
	}
}
