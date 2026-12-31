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
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.admitting
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Issue #1459 (command-model ADR part 1b open point O2, owner ruling O6) on the production wiring:
 * a real [cz.vutbr.fit.interlockSim.context.DefaultSimulationContext] with a [ShuntingLoop] main
 * process, the [NetworkActuatorPort] its Koin scope binds (the `DispatcherAgentModule` construction)
 * and a [DispatchDecisionApplier] draining at the control step. A `request_route` for a train that
 * is neither queued nor active must reserve nothing and be refused with the commit code
 * [DenialCode.UNRESOLVED_TRAIN] (Issue #1464 PR-B; `DROPPED_INVALID` until then); before Issue #1459 the port reserved the route for the
 * invented name, a phantom owner.
 */
@DisplayName("A request_route for an unknown train reserves nothing on the production wiring (Issue #1459)")
@Tag("integration-test")
class UnknownTrainRequestRouteApplierTest : DispatcherKoinTestBase() {
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `a phantom train gets UNRESOLVED_TRAIN and no reservation`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, SIM_END_TIME)
		context.setMainProcess(loop)
		val registry = context.scope.get<PathReservationRegistry>()

		val correlationMap = CommandCorrelationMap()
		val outcomeChannel = AppliedOutcomeChannel()
		val queue = DirectDecisionHandOff(correlationMap)
		val outcomes = mutableListOf<ActionOutcome>()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = context.scope.get<NetworkActuatorPort>(),
				onApproveTrain = admitting(),
				correlationMap = correlationMap,
				outcomeSink = outcomeChannel,
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)
		var heldDuringRun: List<String>? = null
		loop.controlStepListener =
			ControlStepListener {
				applier.onControlStep()
				if (outcomes.isNotEmpty() && heldDuringRun == null) {
					heldDuringRun = registry.getBlocks(PHANTOM).map { it.toString() }
				}
			}

		queue.postAll(listOf(HighLevelCommand.RequestRoute(PHANTOM, "A", "zA")), ActionAuthor.LLM)
		context.run()

		val verdicts = outcomes.map { it.denial?.code }
		assertThat(verdicts, "the applier's verdict").isEqualTo(listOf(DenialCode.UNRESOLVED_TRAIN))
		assertThat(outcomes.map { it.applyFailure }, "legacy apply failures").isEqualTo(listOf(null))
		assertThat(heldDuringRun, "blocks the phantom held after the request").isEqualTo(emptyList())
		val published = outcomeChannel.drainSince(0L)
		assertThat(published.single() is AppliedOutcome.DroppedInvalid, "published outcome: $published").isTrue()
	}

	private companion object {
		const val PHANTOM = "phantom"
		const val SIM_END_TIME = 5L
	}
}
