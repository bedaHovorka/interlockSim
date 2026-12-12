/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.wireScriptedThroughQueue
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * Issue #1582: the scripted queue run's applier gets its command executor and its hold port from the shared
 * factory (`armCommandExecution`), so the scripted arm has a hold port the loop evaluates, as every other arm.
 * Before #1582 it was built by hand with none (the drift the row 5 review of PR #1568 found).
 */
class ScriptedArmHoldPortTest : DispatcherKoinTestBase() {
	@Test
	fun `the scripted arm has a hold port the loop evaluates`() {
		val wiring =
			wireScriptedThroughQueue(
				context = TestFixtures.newShuntingSimulationContext().tracked(),
				planner = ScriptedPlanner.silent("silent"),
				endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME
			)

		assertThat(wiring.loop.holdEvaluator, name = "hold evaluator")
			.isNotNull()
			.isInstanceOf<DefaultTrainLifecyclePort>()
	}
}
