/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP5.5 (#1478): the test-only bridge that applies a scripted high-level command through
 * today's DispatchDecision path until the translator of #1480 runs.
 */
package cz.vutbr.fit.interlockSim.testutil

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import kotlin.test.Test

class ScriptedDecisionBridgeTest {
	@Test
	fun `the scripted commands map onto today's decisions without a change of meaning`() {
		assertThat(HighLevelCommand.ApproveTrain("T1").toDispatchDecision())
			.isEqualTo(DispatchDecision.ApproveTrain("T1"))
		assertThat(HighLevelCommand.ReservePath("T1", "zB", "doA1").toDispatchDecision())
			.isEqualTo(DispatchDecision.ReservePath("T1", "zB", "doA1"))
		assertThat(HighLevelCommand.RequestRoute("T1", "zB", "A").toDispatchDecision())
			.isEqualTo(DispatchDecision.RequestRoute("T1", "zB", "A"))
		assertThat(HighLevelCommand.NoOp("nothing to do").toDispatchDecision())
			.isEqualTo(DispatchDecision.NoAction)
	}

	@Test
	fun `a V2 command has no decision today and fails loudly`() {
		assertFailure { HighLevelCommand.SetRoute("T1", "k5").toDispatchDecision() }
			.isInstanceOf(IllegalArgumentException::class)
			.messageContains("SetRoute")
	}
}
