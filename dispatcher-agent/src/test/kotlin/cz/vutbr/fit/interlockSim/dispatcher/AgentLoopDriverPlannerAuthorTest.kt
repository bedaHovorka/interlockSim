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
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.emptySnapshot
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The author of a planner without a tick source (Issue #1641): `RULE_BASED` by default, as before; the scripted twin of
 * the LLM arm names `LLM`, so its batches go over the routed path as the LLM's.
 */
class AgentLoopDriverPlannerAuthorTest {
	private val handOff = RoutingHandOff()
	private val inbox = handOff.openRun()
	private var tick = 0L

	private val sensorPort: DispatchLoopSensorPort =
		mockk(relaxed = true) {
			every { snapshot() } answers {
				tick++
				DispatchLoopSnapshot.EMPTY.copy(tick = tick, snapshot = emptySnapshot(tick.toDouble()))
			}
		}
	private val controller: SimulationController =
		mockk(relaxed = true) { every { currentSpeedMultiplier() } returns 1.0 }

	private val planner: DispatcherPlanner =
		mockk(relaxed = true) {
			coEvery { plan(any<DispatchObservation>()) } returns listOf(HighLevelCommand.ApproveTrain("T1"))
		}

	private fun driver(plannerAuthor: ActionAuthor?) =
		if (plannerAuthor == null) {
			AgentLoopDriver(
				perceptionPort = mockk(relaxed = true),
				planner = planner,
				commandQueue = DirectDecisionHandOff(),
				controller = controller,
				dispatchLoopSensorPort = sensorPort,
				cycleHandOff = handOff
			)
		} else {
			AgentLoopDriver(
				perceptionPort = mockk(relaxed = true),
				planner = planner,
				commandQueue = DirectDecisionHandOff(),
				controller = controller,
				dispatchLoopSensorPort = sensorPort,
				cycleHandOff = handOff,
				plannerAuthor = plannerAuthor
			)
		}

	@Test
	fun `a planner without a tick source is RULE_BASED by default`() {
		runBlocking { driver(plannerAuthor = null).runCycle() }

		assertThat(inbox.take().entries.map { it.correlation.author }).containsExactly(ActionAuthor.RULE_BASED)
	}

	@Test
	fun `a planner without a tick source hands its batch over under the author it was wired with`() {
		runBlocking { driver(plannerAuthor = ActionAuthor.LLM).runCycle() }

		assertThat(inbox.take().entries.map { it.correlation.author }).containsExactly(ActionAuthor.LLM)
	}
}
