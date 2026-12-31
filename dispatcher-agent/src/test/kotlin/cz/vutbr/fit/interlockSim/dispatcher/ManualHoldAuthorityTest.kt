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

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * Who may end a hold under MANUAL (owner ruling R36, traffic-simulation-expert ruling M1 on #1484): under MANUAL the
 * operator (*výpravčí*) may end any hold, whoever set it; the LLM may not, since the applier drops every LLM command
 * but `no_op`. A change of mode never ends a hold and never touches the hold port. Until the operator panel of #1443
 * part (b) there is no operator producer; [DispatchDecisionApplier.applyCommands] with author `OPERATOR` is the seam
 * it will use.
 */
class ManualHoldAuthorityTest {
	/** The hold port as calls: which trains it holds now, and every call it got. */
	private class RecordingPort : TrainLifecyclePort {
		val held = mutableSetOf<String>()
		val calls = mutableListOf<String>()

		override fun hold(
			trainId: String,
			release: HoldRelease
		): HoldOutcome {
			calls += "hold $trainId"
			held += trainId
			return HoldOutcome.Accepted
		}

		override fun releaseHold(trainId: String): HoldOutcome {
			calls += "releaseHold $trainId"
			held -= trainId
			return HoldOutcome.Accepted
		}
	}

	private val port = RecordingPort()
	private val mode = DispatcherModeState()
	private val applier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = mockk<NetworkActuatorPort>(relaxed = true),
			onApproveTrain = admitting(),
			trainLifecyclePort = port,
			modeState = mode,
			routeTable = HoldCommandFixture.routeTable(),
			snapshotSource = { HoldCommandFixture.snapshot("T1") }
		)

	private fun hold(author: ActionAuthor) =
		applier.applyCommands(listOf(HoldCommandFixture.command("T1")), author, "", 1L)

	private fun releaseHold(author: ActionAuthor) =
		applier.applyCommands(listOf(HighLevelCommand.ReleaseHold("T1")), author, "", 2L)

	@Test
	fun `under MANUAL an LLM release_hold is dropped and the train stays held`() {
		hold(ActionAuthor.LLM)
		mode.setOverride(DispatcherMode.MANUAL)

		releaseHold(ActionAuthor.LLM)

		assertThat(port.held).containsOnly("T1")
		assertThat(port.calls).containsExactly("hold T1")
	}

	@Test
	fun `under MANUAL the operator ends a hold the LLM set`() {
		hold(ActionAuthor.LLM)
		mode.setOverride(DispatcherMode.MANUAL)

		releaseHold(ActionAuthor.OPERATOR)

		assertThat(port.held).isEmpty()
		assertThat(port.calls).containsExactly("hold T1", "releaseHold T1")
	}

	@Test
	fun `a change of mode to MANUAL and back touches no hold`() {
		hold(ActionAuthor.LLM)

		mode.setOverride(DispatcherMode.MANUAL)
		applier.onControlStep()
		mode.clearOverride()
		applier.onControlStep()

		assertThat(port.held).containsOnly("T1")
		assertThat(port.calls).containsExactly("hold T1")
	}

	@Test
	fun `back in AUTO an LLM release_hold ends the hold`() {
		hold(ActionAuthor.LLM)
		mode.setOverride(DispatcherMode.MANUAL)
		releaseHold(ActionAuthor.LLM)
		mode.clearOverride()

		releaseHold(ActionAuthor.LLM)

		assertThat(port.held).isEmpty()
	}
}
