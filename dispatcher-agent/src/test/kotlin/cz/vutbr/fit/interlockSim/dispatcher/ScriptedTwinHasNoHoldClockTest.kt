/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.wireScriptedThroughQueue
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * One idle clock per arm (Issue #1580): the scripted CI twin of an LLM run (`runScriptedThroughQueue`) wraps its
 * control step in [IdleWorkWatchdogStep], whose clause (c) of `ShuntingLoop.hasActionableWork` already counts a
 * held train with no route, so its hold port gets no hold clock.
 */
class ScriptedTwinHasNoHoldClockTest : DispatcherKoinTestBase() {
	@Test
	fun `the scripted twin is bounded by its idle-work step and its hold port has no hold clock`() {
		val wiring =
			wireScriptedThroughQueue(
				context = TestFixtures.newShuntingSimulationContext().tracked(),
				planner = ScriptedPlannerScripts.shuntingLoopTwoTrains(),
				endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME
			)

		assertThat(wiring.loop.controlStepListener, name = "the twin's control step")
			.isNotNull()
			.isInstanceOf(IdleWorkWatchdogStep::class)
		assertThat(wiring.loop.holdEvaluator, name = "the twin's hold port")
			.isNotNull()
			.isInstanceOf(DefaultTrainLifecyclePort::class)
		assertThat((wiring.loop.holdEvaluator as DefaultTrainLifecyclePort).holdClock, name = "the hold clock").isNull()
	}
}
