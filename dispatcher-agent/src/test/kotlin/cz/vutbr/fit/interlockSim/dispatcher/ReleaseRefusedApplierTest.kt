/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1258): tell a refused route release apart from a deferred one.
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.agents.Affordance
import cz.vutbr.fit.interlockSim.dispatcher.agents.CompactTextRenderer
import cz.vutbr.fit.interlockSim.dispatcher.agents.RenderContext
import cz.vutbr.fit.interlockSim.dispatcher.agents.WorkingMemory
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * A dispatcher-authored `cancel_route` carries the port's `RouteRelease.refused` into
 * [AppliedOutcome.Released.refused] and reports it as the denial of its [ActionOutcome] (Issue #1258); a
 * deferred release stays an applied act without a denial. The rendered `cancel_route` text does not change
 * (no LLM-visible change without its own measurement round, #1255).
 */
@DisplayName("DispatchDecisionApplier — refused versus deferred cancel_route (Issue #1258)")
class ReleaseRefusedApplierTest {
	private val refusal = Denial.Plain(DenialCode.RELEASE_REFUSED, "refused at swX; clears only when the train moves")
	private val refused = RouteRelease(true, listOf("k1", "k2"), changedState = false, refused = refusal)
	private val deferred = RouteRelease(true, listOf("k1", "k2"), changedState = true)

	private class Run(
		val released: AppliedOutcome.Released,
		val actionOutcome: ActionOutcome,
		val rendered: String
	)

	private fun cancelRoute(release: RouteRelease): Run {
		val actuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { actuator.releaseRouteDetailed("T-087") } returns release
		val correlationMap = CommandCorrelationMap()
		val outcomeSink = AppliedOutcomeChannel()
		val actionOutcomes = mutableListOf<ActionOutcome>()
		val queue = DirectDecisionHandOff(correlationMap)
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = actuator,
				onApproveTrain = admitting(),
				correlationMap = correlationMap,
				outcomeSink = outcomeSink,
				actionOutcomeSink = ActionOutcomeSink { actionOutcomes += it },
				routeTable = RouteTable.EMPTY
			)
		correlationMap.newCycle()
		queue.postAll(listOf(HighLevelCommand.CancelTrainRoutes("T-087")), ActionAuthor.LLM)
		applier.onControlStep()
		val outcomes = outcomeSink.drainSince(0L)
		val rendered =
			CompactTextRenderer().render(
				RenderContext(
					observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes),
					previous = DispatcherObservation.EMPTY,
					workingMemory = WorkingMemory.EMPTY,
					history = emptyList(),
					affordances = listOf(Affordance.NO_OP)
				)
			)
		return Run(outcomes.single() as AppliedOutcome.Released, actionOutcomes.single(), rendered)
	}

	@Test
	fun `a refused cancel_route carries its denial into the applied outcome and the action outcome`() {
		val run = cancelRoute(refused)

		assertThat(run.released.refused, "Released.refused").isEqualTo(refusal)
		assertThat(run.actionOutcome.phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(run.actionOutcome.denial, "the action outcome's denial").isEqualTo(refusal)
	}

	@Test
	fun `a deferred cancel_route is an applied act without a denial`() {
		val run = cancelRoute(deferred)

		assertThat(run.released.refused, "Released.refused").isNull()
		assertThat(run.actionOutcome.phase).isEqualTo(ActionPhase.APPLIED)
		assertThat(run.actionOutcome.denial, "no denial").isNull()
	}

	@Test
	fun `the rendered cancel_route text of a refusal equals that of a deferral (no prompt change)`() {
		assertThat(cancelRoute(refused).rendered).isEqualTo(cancelRoute(deferred).rendered)
	}
}
