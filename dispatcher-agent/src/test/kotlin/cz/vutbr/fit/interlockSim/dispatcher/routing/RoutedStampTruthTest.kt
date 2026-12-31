/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): a routed command's stamp says what its action outcome says.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.prop
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.isDecisionFamily
import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * A routed command the per-decision path did not carry out is never stamped `Done` (Issue #1481, fix round 1):
 * the stamp is the refusal the action outcome carries, `NotCarried` for a gate drop or a duplicate, and the
 * executor's own answer for a hold with no lifecycle port.
 */
class RoutedStampTruthTest {
	private val fixture = RoutedDrainFixture()
	private val admitted = mutableListOf<String>()

	private fun applier(
		actuator: NetworkActuatorPort = mockk(relaxed = true),
		onApproveTrain: (String) -> AdmissionOutcome = admitting { admitted += it },
		activeTrains: (() -> Int)? = null,
		maxConcurrentTrains: Int = 1,
		modeState: DispatcherModeState? = null
	) = DispatchDecisionApplier(
		queue = DirectDecisionHandOff(),
		networkActuator = actuator,
		onApproveTrain = onApproveTrain,
		activeTrainCountProvider = activeTrains,
		maxConcurrentTrains = maxConcurrentTrains,
		modeState = modeState,
		actionOutcomeSink = { fixture.actionOutcomes += it },
		snapshotSource = fixture::published,
		routed = fixture.pipeline,
		routeTable = RouteTable.EMPTY
	)

	private fun admit(train: String): Pair<LowLevelCommand, RoutedDecision> =
		LowLevelCommand.AdmitTrain(train, ActionAuthor.LLM, 0L) to fixture.parent(HighLevelCommand.ApproveTrain(train))

	@Test
	fun `with one free slot the second of two routed approvals is refused CAP_EXCEEDED_APPLY and not stamped Done`() {
		val applier = applier(activeTrains = { admitted.size }, maxConcurrentTrains = 1)
		fixture.post(admit("T1"), admit("T2"))

		fixture.drain(applier)

		assertThat(admitted).containsExactly("T1")
		val results = fixture.results()
		assertThat(results.first(), name = "first stamp").isEqualTo(CommitResult.Admitted)
		assertThat(results.last(), name = "second stamp")
			.isInstanceOf(CommitResult.Refused::class)
			.prop(CommitResult.Refused::denial)
			.prop("code") { it.code }
			.isEqualTo(DenialCode.CAP_EXCEEDED_APPLY)
		assertThat(fixture.actionOutcomes.map { it.denial?.code }, name = "action outcomes")
			.containsExactly(null, DenialCode.CAP_EXCEEDED_APPLY)
	}

	@Test
	fun `a routed command dropped for a bad argument is stamped with the same DROPPED_INVALID refusal`() {
		val applier = applier(onApproveTrain = admitting { throw IllegalArgumentException("blank train") })
		fixture.post(admit("T1"))

		fixture.drain(applier)

		assertThat(fixture.results())
			.single()
			.isInstanceOf(CommitResult.Refused::class)
			.prop(CommitResult.Refused::denial)
			.prop("code") { it.code }
			.isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(fixture.actionOutcomes.map { it.denial?.code }).containsExactly(DenialCode.DROPPED_INVALID)
	}

	@Test
	fun `a routed command the MANUAL mode drops is stamped NotCarried and reports no outcome`() {
		val applier = applier(modeState = DispatcherModeState(DispatcherMode.MANUAL))
		fixture.post(admit("T1"))

		fixture.drain(applier)

		assertThat(admitted, name = "admitted").isEmpty()
		// The interim gate-drop stamp, pinned exactly: #1482 must not count it as a denial (see gateDenial's KDoc).
		assertThat(fixture.results()).containsExactly(
			CommitResult.NotCarried(
				Denial.Plain(
					DenialCode.DROPPED_INVALID,
					"ApproveTrain was dropped by the dispatcher mode gate and not carried out"
				)
			)
		)
		assertThat(fixture.actionOutcomes, name = "action outcomes").isEmpty()
	}

	@Test
	fun `a routed command the MANUAL gate drops is stamped NotCarried`() {
		// Issue #1619: converted from the SEMI_AUTO approver's reject, which no longer runs at the drain (a SEMI_AUTO
		// parent waits as a row before the queue); the gate that still stops a routed command at the drain is MANUAL's.
		val applier = applier(modeState = DispatcherModeState(DispatcherMode.MANUAL))
		fixture.post(admit("T1"))

		fixture.drain(applier)

		assertThat(admitted, name = "admitted").isEmpty()
		assertThat(fixture.results()).single().isInstanceOf(CommitResult.NotCarried::class)
	}

	@Test
	fun `a routed duplicate of a route already applied is stamped NotCarried, not Done`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute("T1", "A", "B") } returns RouteRequestResult.Reserved("T1", 2)
			}
		val applier = applier(actuator = actuator)
		val decision = HighLevelCommand.RequestRoute("T1", "A", "B")
		val first = LowLevelCommand.RequestTrainRoute("T1", "A", "B", ActionAuthor.LLM, 0L)
		val duplicate = first.copy(parentSeq = 1L)
		fixture.post(first to fixture.parent(decision), duplicate to fixture.parent(decision))

		fixture.drain(applier)

		val results = fixture.results()
		assertThat(results.first(), name = "first stamp").isInstanceOf(CommitResult.RouteRequested::class)
		assertThat(results.last(), name = "duplicate stamp")
			.isInstanceOf(CommitResult.NotCarried::class)
			.prop(CommitResult.NotCarried::denial)
			.prop("code") { it.code }
			.isEqualTo(DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET)
	}

	/**
	 * Issue #1483 retired the hold decision, so no routed parent can carry a `Hold` or a `ReleaseHold` any more: a
	 * hold reaches the one executor only inline, where `NetworkCommandExecutorTest` pins its
	 * `NoTrainLifecyclePort` stamp. This pins that the routed path has no hold form left to stamp.
	 */
	@Test
	fun `a hold has no routed decision form, so no routed hold reaches the applier`() {
		assertThat(HighLevelCommand.HoldTrain("T1", forTrain = "T2", clearOf = "S1").isDecisionFamily(), name = "hold")
			.isFalse()
		assertThat(HighLevelCommand.ReleaseHold("T1").isDecisionFamily(), name = "release").isFalse()
	}
}
