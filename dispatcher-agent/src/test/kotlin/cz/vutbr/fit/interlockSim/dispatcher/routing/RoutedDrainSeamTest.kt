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
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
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
			queue = ActuatorCommandQueue(),
			networkActuator = actuator,
			onApproveTrain = { admitted += it },
			actionOutcomeSink = { fixture.actionOutcomes += it },
			snapshotSource = fixture::published,
			routed = fixture.pipeline
		)

	@Test
	fun `a reroute replacement whose cancellation is deferred is not carried out and both outcomes surface`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R1") } returns
					RouteRelease(anyReleased = true, deferredBlockIds = listOf("b1"))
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
			release to fixture.parent(DispatchDecision.ReleaseRoute("T1")),
			replacement to fixture.parent(DispatchDecision.RequestRoute("T1", "A", "B"))
		)

		fixture.drain(applier)

		val results = fixture.results()
		assertThat(results.first(), name = "cancellation stamp").isInstanceOf(CommitResult.RouteReleased::class)
		assertThat(results.last(), name = "replacement stamp")
			.isInstanceOf(CommitResult.NotCarried::class)
			.prop(CommitResult.NotCarried::denial)
			.prop("code") { it.code }
			.isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(fixture.actionOutcomes.map { it.authored.decisionKind to it.denial?.code }, name = "outcomes")
			.containsExactly("ReleaseRoute" to null, "RequestRoute" to DenialCode.PRECONDITION_CHANGED)
		verify(exactly = 0) { actuator.requestRoute(any(), any(), any()) }
		verify(exactly = 0) { actuator.requestRoute(any(), any(), any(), any()) }
	}

	@Test
	fun `an applier without a switch-condition reader refuses a routed SetSwitch and never moves the switch`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) { every { setSwitchPosition(any(), any()) } returns true }
		val applier = applier(actuator)
		val setSwitch = LowLevelCommand.SetSwitch("vA", RailSwitch.Conf.BRANCH, ActionAuthor.LLM, 0L)
		fixture.post(setSwitch to fixture.parent(DispatchDecision.SetSwitchPosition("vA", RailSwitch.Conf.BRANCH)))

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
	 * Characterization of the 1:N limitation documented on `DispatchDecisionApplier.executeRouted`: a parent
	 * decision whose translation has two commands runs the per-decision path once per command, so it reports two
	 * outcomes. Every V1 decision translates to one command, so production never meets it today; keying the path on
	 * the parent is owed before SP11 routes V2 commands, and this test changes with it.
	 */
	@Test
	fun `a parent with two routed commands runs the per-decision path once per command`() {
		val applier = applier(mockk(relaxed = true))
		val parent = fixture.parent(DispatchDecision.ApproveTrain("T1"))
		fixture.post(
			LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L) to parent,
			LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 1L) to parent
		)

		fixture.drain(applier)

		assertThat(admitted, name = "admissions").containsExactly("T1", "T1")
		assertThat(fixture.actionOutcomes, name = "outcomes of the one decision").hasSize(2)
		assertThat(fixture.results()).containsExactly(CommitResult.Admitted, CommitResult.Admitted)
	}
}
