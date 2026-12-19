/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * The inline arm gates an emergency post at its drain like the routed arm (Issue #1484 review): an LLM post
 * accepted in AUTO is dropped when the operator has switched to MANUAL before the drain, and the drop is a gate
 * drop (`NotCarried`), not a refusal of the route the post named.
 */
class InlineEmergencyModeGateTest : DispatcherKoinTestBase() {
	@Test
	fun `an LLM emergency post accepted in AUTO is dropped by the inline drain once the mode is MANUAL`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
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
		val modeState = DispatcherModeState(DispatcherMode.AUTO)
		val commits = mutableListOf<CommandCommit>()
		val applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = DefaultNetworkActuatorPort(env = context),
				onApproveTrain = loop::approveQueuedTrain,
				commandExecution = execution,
				modeState = modeState,
				snapshotSource = loop::latestDispatchLoopSnapshot,
				commitObserver = { commits += it },
				routeTable = RouteTable.EMPTY
			)
		val accepted =
			EmergencyPoster(
				execution.emergencyQueue,
				modeState
			).post(LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L))
		modeState.setOverride(DispatcherMode.MANUAL)

		applier.onControlStep()

		assertThat(accepted, name = "the post was accepted in AUTO").isEqualTo(true)
		assertThat(commits.size, name = "commits of the inline emergency drain").isEqualTo(1)
		assertThat(commits.single().result, name = "the result under MANUAL").isInstanceOf(CommitResult.NotCarried::class)
	}

	private companion object {
		const val END_TIME = 60L
	}
}
