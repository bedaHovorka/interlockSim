/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * TRIPWIRE, not a fix: the Praha AI example's idle-work bound carries no planned dwell today, because no
 * timetable-driven arrivals are wired (#1447), so `effectiveIdleBoundSimSeconds` passes
 * `longestPlannedDwellSeconds = 0.0` to `IdleWorkWatchdog.boundFor`. The Praha peak timetable plans a dwell of up
 * to 1500 s (`IdleBoundCoversPrahaDwellTest`), which the default bound of 300 s does not cover. This test fails
 * the day the wired traffic changes its bound, so the leaf of #1447 that feeds the dwell cannot land unnoticed.
 * Since Issue #1587 the bound's source is the run's declared model profile, not the dispatcher configuration.
 */
@DisplayName("Idle bound of the Praha AI example carries no planned dwell yet - tripwire (Issue #1485, #1447)")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class IdleBoundPrahaDwellTripwireTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `the Praha AI idle bound is the model profile's bound, so no planned dwell is wired`() {
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI
		).use { context ->
			val step = (context.mainProcess as? ShuntingLoop)?.controlStepListener
			assertThat(step, name = "prahaHlavniNadraziAI control step").isNotNull().isInstanceOf(IdleWorkWatchdogStep::class)

			assertThat(
				(step as IdleWorkWatchdogStep).watchdog.boundSimSeconds,
				name =
					"Praha AI idle bound: the traffic now carries a planned dwell (#1447). Feed it into " +
						"effectiveIdleBoundSimSeconds and this tripwire"
			).isEqualTo(context.scope.get<DispatcherModelProfile>().idleBoundSimSeconds)
		}
	}
}
