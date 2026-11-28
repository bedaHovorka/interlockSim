/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.testutil

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import org.junit.jupiter.api.Test

/**
 * The finishing and classifying steps of the scripted queue adapter ([runScriptedThroughQueue], Issue
 * #1479), without a simulation.
 */
class ScriptedQueueRunTest {
	@Test
	fun `scriptedTickOutcome counts a tick of only NoAction as an LLM no_op`() {
		val approve = DispatchDecision.ApproveTrain("x")

		assertThat(scriptedTickOutcome(emptyList()), name = "nothing written").isEqualTo(TickOutcome.LLM_NO_OP)
		assertThat(scriptedTickOutcome(listOf(DispatchDecision.NoAction)), name = "one NoAction")
			.isEqualTo(TickOutcome.LLM_NO_OP)
		assertThat(scriptedTickOutcome(listOf(DispatchDecision.NoAction, DispatchDecision.NoAction)), name = "two NoAction")
			.isEqualTo(TickOutcome.LLM_NO_OP)
		assertThat(scriptedTickOutcome(listOf(DispatchDecision.NoAction, approve)), name = "NoAction and a command")
			.isEqualTo(TickOutcome.LLM_ACTIONS)
	}
}
