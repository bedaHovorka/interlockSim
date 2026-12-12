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
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The idle-work bound of the Praha AI examples and the planned dwell (Issue #1485, #1447, #1590): the peak AI example
 * runs the peak timetable, whose longest planned dwell (1500 s, `IdleBoundCoversPrahaDwellTest`) enters
 * `IdleWorkWatchdog.boundFor`; the low-traffic AI example plans no dwell and keeps the configured bound. The test fails
 * the day either wiring changes its bound.
 */
@DisplayName("Idle bound of the Praha AI examples carries the planned dwell of the peak only (Issue #1485, #1590)")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class IdleBoundPrahaDwellTripwireTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun boundOf(example: String): Double =
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			example
		).use { context ->
			val step = (context.mainProcess as? ShuntingLoop)?.controlStepListener
			assertThat(step, name = "$example control step").isNotNull().isInstanceOf(IdleWorkWatchdogStep::class)
			(step as IdleWorkWatchdogStep).watchdog.boundSimSeconds
		}

	@Test
	fun `the peak AI idle bound covers the longest planned dwell`() {
		val configured = get<DispatcherRunConfig>().idleBoundSimSeconds

		assertThat(PrahaPeakTimetable.longestPlannedDwellSeconds, name = "longest planned dwell").isEqualTo(1500.0)
		assertThat(boundOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI), name = "prahaHlavniNadraziPeakAI idle bound")
			.isEqualTo(IdleWorkWatchdog.boundFor(configured, PrahaPeakTimetable.longestPlannedDwellSeconds))
	}

	/** Issue #1643: the 16-train level keeps train 18 (25 min), so its AI example takes the peak's bound term. */
	@Test
	fun `the level-16 AI idle bound covers the longest planned dwell of the level`() {
		val configured = get<DispatcherRunConfig>().idleBoundSimSeconds
		val dwell = PrahaPeakTimetable.Level.LEVEL_16.longestPlannedDwellSeconds

		assertThat(dwell, name = "longest planned dwell of the level")
			.isEqualTo(PrahaPeakTimetable.longestPlannedDwellSeconds)
		assertThat(boundOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI), name = "prahaHlavniNadraziLevel16AI idle bound")
			.isEqualTo(IdleWorkWatchdog.boundFor(configured, dwell))
	}

	@Test
	fun `the low-traffic Praha AI idle bound is the configured bound`() {
		assertThat(boundOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_AI), name = "prahaHlavniNadraziAI idle bound")
			.isEqualTo(get<DispatcherRunConfig>().idleBoundSimSeconds)
	}
}
