/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1572, ruling R37): the duplicate-skip ruling leaves the V1 cycle message byte for byte.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import ai.koog.agents.core.agent.AIAgent
import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgentImpl
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The V1 cycle message after a cycle whose second `request_route` was a skipped duplicate (Issue #1572). The skip
 * publishes no outcome line, so the model reads exactly the line of the granted request, as before the ruling. A
 * change of this text is a V1 behaviour change: it needs an amendment line in ADR part 2 §2.7 and its own V1
 * measurement round (#1445).
 */
class DuplicateSkipV1CycleMessageTest {
	@Test
	fun `a skipped duplicate request_route leaves the outcomes block of the next cycle byte for byte`() {
		val fixture = RoutedDrainFixture()
		val channel = AppliedOutcomeChannel()
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute("T1", "A", "B") } returns RouteRequestResult.Reserved("T1", 2)
			}
		val applier =
			DispatchDecisionApplier(
				queue = ActuatorCommandQueue(),
				networkActuator = actuator,
				onApproveTrain = {},
				outcomeSink = channel,
				snapshotSource = fixture::published,
				routed = fixture.pipeline
			)
		val decision = DispatchDecision.RequestRoute("T1", "A", "B")
		val first = LowLevelCommand.RequestTrainRoute("T1", "A", "B", ActionAuthor.LLM, 0L)
		fixture.post(first to fixture.parent(decision), first.copy(parentSeq = 1L) to fixture.parent(decision))
		fixture.drain(applier)

		val prompt = nextCyclePrompt(channel)

		assertThat(prompt.substringAfter(OUTCOMES_HEADER).substringBefore("\nDispatch cycle"), name = "outcomes block")
			.isEqualTo("\n- request_route for \"T1\" (A -> B): applied — 2 block(s) reserved.")
	}

	/** The user prompt of the next cycle of a V1 agent that reads [channel]. */
	private fun nextCyclePrompt(channel: AppliedOutcomeChannel): String {
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		val agent = KoogDispatchAgentImpl(aiAgent, outcomeFeed = channel)
		val observation =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY,
				unapprovedTrains = emptyList(),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)
		runBlocking { agent.decideAsync(observation) }
		return prompts.single()
	}

	private companion object {
		const val OUTCOMES_HEADER = "OUTCOMES OF YOUR PREVIOUS ACTIONS (since your last cycle):"
	}
}
