/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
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
 * The emergency channel skips the SEMI_AUTO row (ADR part 1 §4; Issue #1619, ruling E; #1484): a restricting command
 * never waits for approval. While a row waits, an emergency post commits at the next drain and never enters the row.
 */
class SemiAutoEmergencySkipsRowTest : DispatcherKoinTestBase() {
	@Test
	fun `an emergency post commits while a SEMI_AUTO row waits and never enters the row`() {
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
		val modeState = DispatcherModeState(DispatcherMode.SEMI_AUTO)
		val rows = SemiAutoRowHolder()
		val waiting =
			rows.hold(LowLevelBatch(0L, 0L, 0L, listOf(LowLevelCommand.AdmitTrain("T9", ActionAuthor.LLM, 0L))), "admit T9")
		val commits = mutableListOf<CommandCommit>()
		val applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = DefaultNetworkActuatorPort(env = context),
				onApproveTrain = loop::approveQueuedTrain,
				commandExecution = execution,
				modeState = modeState,
				semiAutoRows = rows,
				snapshotSource = loop::latestDispatchLoopSnapshot,
				commitObserver = { commits += it },
				routeTable = RouteTable.EMPTY
			)
		val accepted =
			EmergencyPoster(execution.emergencyQueue, modeState)
				.post(LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L))

		applier.onControlStep()

		assertThat(accepted, name = "accepted in SEMI_AUTO").isTrue()
		assertThat(commits.single().isEmergency, name = "the emergency post committed at the drain").isTrue()
		assertThat(rows.views().map { it.id }, name = "the rows: only the waiting one").isEqualTo(listOf(waiting.id))
		assertThat(rows.views().single().state).isEqualTo(SemiAutoRowState.WAITING)
	}

	private companion object {
		const val END_TIME = 60L
	}
}
