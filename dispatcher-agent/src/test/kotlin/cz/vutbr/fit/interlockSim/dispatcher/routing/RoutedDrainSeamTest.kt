/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): the routed drain keeps row 2's contract (#1480): reroute gating and the fail-closed SetSwitch.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.prop
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

/**
 * The rebase seam of row 3 on row 2 (Issue #1481 on #1480): the routed drain executes through the applier's one
 * fail-closed executor and honours the reroute gating.
 */
class RoutedDrainSeamTest {
	private val fixture = RoutedDrainFixture()
	private val admitted = mutableListOf<String>()

	private fun applier(actuator: NetworkActuatorPort) =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = actuator,
			onApproveTrain = admitting { admitted += it },
			actionOutcomeSink = { fixture.actionOutcomes += it },
			snapshotSource = fixture::published,
			routed = fixture.pipeline,
			routeTable = RouteTable.EMPTY
		)

	@Test
	fun `a reroute replacement whose cancellation is deferred reaches the kernel and both outcomes surface`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R1") } returns
					RouteRelease(anyReleased = true, deferredBlockIds = listOf("b1"))
				every { requestRoute("T1", "A", "B") } returns RouteRequestResult.Reserved("T1", 1)
			}
		val applier = applier(actuator)
		val release = LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L)
		val replacement =
			LowLevelCommand.SetRoute(
				train = "T1",
				fromName = "A",
				toName = "B",
				routeKey = null,
				precondition = null,
				afterReleaseOf = "R1",
				author = ActionAuthor.LLM,
				parentSeq = 1L
			)
		fixture.post(
			release to fixture.parent(HighLevelCommand.CancelTrainRoutes("T1")),
			replacement to fixture.parent(HighLevelCommand.RequestRoute("T1", "A", "B"))
		)

		fixture.drain(applier)

		val results = fixture.results()
		assertThat(results.first(), name = "cancellation stamp").isInstanceOf(CommitResult.RouteReleased::class)
		// Issue #1639: the approach lock put the start signal to STOP; the kernel judges the replacement.
		assertThat(results.last(), name = "replacement stamp").isInstanceOf(CommitResult.RouteRequested::class)
		assertThat(fixture.actionOutcomes.map { it.authored.decisionKind to it.denial?.code }, name = "outcomes")
			.containsExactly("ReleaseRoute" to null, "RequestRoute" to null)
		verify(exactly = 1) { actuator.requestRoute("T1", "A", "B") }
	}

	@Test
	fun `an applier without a switch-condition reader refuses a routed SetSwitch and never moves the switch`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) { every { setSwitchPosition(any(), any()) } returns true }
		val applier = applier(actuator)
		val setSwitch = LowLevelCommand.SetSwitch("vA", RailSwitch.Conf.BRANCH, ActionAuthor.LLM, 0L)
		fixture.post(setSwitch to fixture.parent(HighLevelCommand.SetRoute("T1", target = "B")))

		fixture.drain(applier)

		assertThat(fixture.results())
			.single()
			.isInstanceOf(CommitResult.Refused::class)
			.prop(CommitResult.Refused::denial)
			.prop("code") { it.code }
			.isEqualTo(DenialCode.CONFLICT)
		verify(exactly = 0) { actuator.setSwitchPosition(any(), any()) }
	}

	/**
	 * The 1:N seam (Issue #1572, ruling R37 Q1): a parent decision whose translation has two commands runs the
	 * per-decision path once for the parent and reports one outcome; both commands are carried out and stamped.
	 * `OutcomePerParentTest` pins the rest of the per-parent contract.
	 */
	@Test
	fun `a parent with two routed commands carries out both and reports one outcome`() {
		val applier = applier(mockk(relaxed = true))
		val parent = fixture.parent(HighLevelCommand.ApproveTrain("T1"))
		fixture.post(
			LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L) to parent,
			LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 1L) to parent
		)

		fixture.drain(applier)

		assertThat(admitted, name = "admissions").containsExactly("T1", "T1")
		assertThat(fixture.actionOutcomes, name = "outcomes of the one decision").hasSize(1)
		assertThat(fixture.results()).containsExactly(CommitResult.Admitted, CommitResult.Admitted)
	}
}
