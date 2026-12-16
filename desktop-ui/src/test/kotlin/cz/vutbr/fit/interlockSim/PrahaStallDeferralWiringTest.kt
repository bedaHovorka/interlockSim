/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.11 (Issue #1675): the stall deferral at the wiring of the examples.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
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
 * The stall deferral of Issue #1675 at the wiring: every example with a planned dwell (the six Praha timetable arms)
 * arms it with the hard bound 180 s + the longest planned dwell of the train list it runs (1680 s), strictly below the
 * effective idle bound of the same traffic; every other example arms nothing and keeps the 180 s stop. Contexts are
 * built, never run.
 */
@DisplayName("Stall deferral wiring (#1675): the hard bound of every example with a planned dwell")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PrahaStallDeferralWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun boundOf(example: String): Double? =
		createExampleContextFromMap(get<ExampleRegistry>().examples, get<SimulationContextFactory>(), example).use {
			(it.mainProcess as ShuntingLoop).stallDeferralBoundSeconds
		}

	@Test
	fun `every example with a planned dwell arms the bound below its idle bound`() {
		val configured = get<DispatcherRunConfig>().idleBoundSimSeconds
		val dwell = PrahaPeakTimetable.Level.LEVEL_16.longestPlannedDwellSeconds
		val timetableExamples =
			mapOf(
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK to PrahaPeakTimetable.longestPlannedDwellSeconds,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI to PrahaPeakTimetable.longestPlannedDwellSeconds,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16 to dwell,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI to dwell,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED to dwell,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI to dwell
			)
		for ((example, longest) in timetableExamples) {
			val bound = boundOf(example)
			assertThat(bound, name = "$example hard bound").isNotNull().isEqualTo(PRAHA_BOUND)
			assertThat(checkNotNull(bound), name = "$example hard bound against its idle bound")
				.isLessThan(IdleWorkWatchdog.boundFor(configured, longest))
		}
	}

	@Test
	fun `an example without a planned dwell arms nothing`() {
		for (example in listOf(ExampleNames.SHUNTING_LOOP, ExampleNames.PRAHA_HLAVNI_NADRAZI)) {
			assertThat(boundOf(example), name = "$example hard bound").isNull()
		}
	}

	private companion object {
		/** 180 s + the longest planned dwell of 1500 s (Issue #1675). */
		const val PRAHA_BOUND = 1680.0
	}
}
