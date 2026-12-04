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
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.runScriptedThroughQueue
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * The idle-work trigger of the run watchdog (Issue #1485) is armed in the CI twin and does not stop a run in
 * which the dispatcher works: the two-train script on `shuntingLoop` still completes naturally, and the
 * watchdog acts never.
 */
class NormalScriptedRunNotStoppedByIdleWatchdogTest : DispatcherKoinTestBase() {
	@Test
	fun `the two-train script with the idle-work trigger armed at the default bound completes naturally`() {
		val run =
			runScriptedThroughQueue(
				context = TestFixtures.newShuntingSimulationContext().tracked(),
				planner = ScriptedPlannerScripts.shuntingLoopTwoTrains(),
				endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME
			)

		assertThat(run.loop.controlStepListener, name = "the twin's control step")
			.isNotNull()
			.isInstanceOf(IdleWorkWatchdogStep::class)
		assertThat(run.snapshot.endCause).isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(run.snapshot.countedAutomatics?.get(CountedAutomatic.WATCHDOG_STOP.name), name = "C14 row")
			.isEqualTo(0L)
		assertThat(run.railwayOutcome.trainsExited, name = "trains exited").isEqualTo(2)
	}
}
