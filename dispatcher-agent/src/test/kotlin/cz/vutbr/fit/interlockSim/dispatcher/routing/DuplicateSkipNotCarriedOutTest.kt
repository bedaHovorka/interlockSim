/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1572, ruling R37 B1): a skipped duplicate route is not a command carried out.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

/**
 * A route request for a route the train was granted already is skipped by the applier's duplicate guard. Ruling R37
 * (B1): the skip is not a command carried out. Its action outcome carries the `ROUTE_ALREADY_HELD_TO_SAME_TARGET`
 * denial its stamp carries, so it is never [ActionPhase.APPLIED] and never restarts the idle-work clock
 * (`IdleWorkWatchdogStep.commandSink` counts only `APPLIED`). The code is a PRE_CHECK code, so the outcome's phase is
 * [ActionPhase.REJECTED_BY_VALIDATOR] (the [ActionOutcome] stage invariant). It publishes no [AppliedOutcome] (the V1
 * cycle message is unchanged) and counts no failed reservation and no block transition.
 */
class DuplicateSkipNotCarriedOutTest {
	@Test
	fun `a routed duplicate request_route reports the denial its stamp carries and publishes no outcome line`() {
		val fixture = RoutedDrainFixture()
		val channel = AppliedOutcomeChannel()
		val failed = mutableListOf<String>()
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute("T1", "A", "B") } returns RouteRequestResult.Reserved("T1", 2)
			}
		val applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = actuator,
				onApproveTrain = admitting(),
				onFailedReservation = { train, _ -> failed += train },
				outcomeSink = channel,
				actionOutcomeSink = { fixture.actionOutcomes += it },
				snapshotSource = fixture::published,
				routed = fixture.pipeline,
				routeTable = RouteTable.EMPTY
			)
		val decision = HighLevelCommand.RequestRoute("T1", "A", "B")
		val first = LowLevelCommand.RequestTrainRoute("T1", "A", "B", ActionAuthor.LLM, 0L)
		fixture.post(first to fixture.parent(decision), first.copy(parentSeq = 1L) to fixture.parent(decision))

		fixture.drain(applier)

		assertThat(fixture.results().last(), name = "duplicate stamp")
			.isInstanceOf(CommitResult.NotCarried::class)
			.prop(CommitResult.NotCarried::denial)
			.prop("code") { it.code }
			.isEqualTo(DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET)
		assertThat(fixture.actionOutcomes.map { it.phase to it.denial?.code }, name = "action outcomes")
			.containsExactly(
				ActionPhase.APPLIED to null,
				ActionPhase.REJECTED_BY_VALIDATOR to DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET
			)
		assertThat(channel.drainSince(0L).map { it::class }, name = "outcome lines")
			.containsExactly(AppliedOutcome.Reserved::class)
		assertThat(failed, name = "failed reservations").isEqualTo(emptyList<String>())
		verify(exactly = 1) { actuator.requestRoute("T1", "A", "B") }
	}

	@Test
	fun `an inline duplicate ReservePath reports the denial and counts neither a failure nor a second transition`() {
		val outcomes = mutableListOf<ActionOutcome>()
		val failed = mutableListOf<String>()
		var transitions = 0
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute(any(), any(), any()) } returns RouteRequestResult.Reserved("T1", 1)
			}
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = actuator,
				onApproveTrain = admitting(),
				onBlockTransition = { transitions++ },
				onFailedReservation = { train, _ -> failed += train },
				actionOutcomeSink = { outcomes += it },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(
			listOf(HighLevelCommand.ReservePath("T1", "zB", "doA1"), HighLevelCommand.ReservePath("T1", "zB", "doA1")),
			ActionAuthor.RULE_FALLBACK
		)
		applier.onControlStep()

		assertThat(outcomes.map { it.phase to it.denial?.code }, name = "action outcomes")
			.containsExactly(
				ActionPhase.APPLIED to null,
				ActionPhase.REJECTED_BY_VALIDATOR to DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET
			)
		assertThat(transitions, name = "block transitions").isEqualTo(1)
		assertThat(failed, name = "failed reservations").isEqualTo(emptyList<String>())
	}
}
