/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The MANUAL author table on the routed path of a parent of several commands (Issue #1572's `executePart`; owner
 * ruling R36, traffic-simulation-expert rulings M1 and M2 on #1484): the gate reads the parent's author. A parent of
 * the LLM whose part ends a hold is dropped whole, every part `NotCarried`; the same parent of the operator is carried
 * out and the hold ends; `EMERGENCY_SYSTEM` passes the gate only with a restricting command, which never travels in a
 * routed batch, so its parent here is dropped too. The emergency channel itself is never mode-gated for
 * `EMERGENCY_SYSTEM` (`ManualEmergencyAuthorTest`).
 */
class ManualMultiPartParentTest {
	private val fixture = RoutedDrainFixture()
	private val releases = mutableListOf<String>()
	private val port =
		object : TrainLifecyclePort {
			override fun hold(
				trainId: String,
				release: HoldRelease
			): HoldOutcome = HoldOutcome.Accepted

			override fun releaseHold(trainId: String): HoldOutcome {
				releases += trainId
				return HoldOutcome.Accepted
			}
		}

	private val applier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = mockk(relaxed = true),
			onApproveTrain = admitting(),
			trainLifecyclePort = port,
			modeState = DispatcherModeState(DispatcherMode.MANUAL),
			snapshotSource = fixture::published,
			routed = fixture.pipeline,
			routeTable = RouteTable.EMPTY
		)

	/** Posts one parent of [author] with two parts, the second ending the hold of T1, and drains it. */
	private fun drainTwoPartParent(author: ActionAuthor) {
		val parent = fixture.parent(HighLevelCommand.ApproveTrain("T2"), author = author)
		fixture.post(
			LowLevelCommand.AdmitTrain("T2", author, 0L) to parent,
			LowLevelCommand.ReleaseHold("T1", author, 0L) to parent
		)
		fixture.drain(applier)
	}

	@Test
	fun `under MANUAL an LLM parent whose part ends a hold is dropped whole`() {
		drainTwoPartParent(ActionAuthor.LLM)

		assertThat(releases).isEmpty()
		fixture.results().forEach { assertThat(it).isInstanceOf<CommitResult.NotCarried>() }
	}

	@Test
	fun `under MANUAL the same parent of the operator is carried out and ends the hold`() {
		drainTwoPartParent(ActionAuthor.OPERATOR)

		assertThat(releases).containsExactly("T1")
	}

	@Test
	fun `under MANUAL a parent of EMERGENCY_SYSTEM with no restricting command is dropped`() {
		drainTwoPartParent(ActionAuthor.EMERGENCY_SYSTEM)

		assertThat(releases).isEmpty()
	}
}
