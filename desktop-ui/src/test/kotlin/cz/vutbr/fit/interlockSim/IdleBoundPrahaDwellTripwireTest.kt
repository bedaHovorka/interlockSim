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
 * `IdleWorkWatchdog.boundFor`; the low-traffic AI example plans no dwell and keeps the bound of its model profile. The
 * test fails the day either wiring changes its bound. Since Issue #1587 the bound's source is the run's declared model
 * profile, not the dispatcher configuration.
 */
@DisplayName("Idle bound of the Praha AI examples carries the planned dwell of the peak only (Issue #1485, #1590)")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class IdleBoundPrahaDwellTripwireTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** The armed idle bound of [example] and the idle bound of the model profile its run declares (Issue #1587). */
	private fun boundsOf(example: String): Pair<Double, Double> =
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			example
		).use { context ->
			val step = (context.mainProcess as? ShuntingLoop)?.controlStepListener
			assertThat(step, name = "$example control step").isNotNull().isInstanceOf(IdleWorkWatchdogStep::class)
			(step as IdleWorkWatchdogStep).watchdog.boundSimSeconds to
				context.scope.get<DispatcherModelProfile>().idleBoundSimSeconds
		}

	@Test
	fun `the peak AI idle bound covers the longest planned dwell`() {
		val (armed, profileBound) = boundsOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI)

		assertThat(PrahaPeakTimetable.longestPlannedDwellSeconds, name = "longest planned dwell").isEqualTo(1500.0)
		assertThat(armed, name = "prahaHlavniNadraziPeakAI idle bound")
			.isEqualTo(IdleWorkWatchdog.boundFor(profileBound, PrahaPeakTimetable.longestPlannedDwellSeconds))
	}

	/** Issue #1643: the 16-train level keeps train 18 (25 min), so its AI example takes the peak's bound term. */
	@Test
	fun `the level-16 AI idle bound covers the longest planned dwell of the level`() {
		val (armed, profileBound) = boundsOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI)
		val dwell = PrahaPeakTimetable.Level.LEVEL_16.longestPlannedDwellSeconds

		assertThat(dwell, name = "longest planned dwell of the level")
			.isEqualTo(PrahaPeakTimetable.longestPlannedDwellSeconds)
		assertThat(armed, name = "prahaHlavniNadraziLevel16AI idle bound")
			.isEqualTo(IdleWorkWatchdog.boundFor(profileBound, dwell))
	}

	/** Issue #1642: the late-and-bunched AI example runs the same 16 trains, so it takes the same bound term. */
	@Test
	fun `the late-and-bunched AI idle bound covers the longest planned dwell of the level`() {
		val configured = get<DispatcherRunConfig>().idleBoundSimSeconds
		val dwell = PrahaPeakTimetable.Level.LEVEL_16.longestPlannedDwellSeconds

		assertThat(
			boundOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI),
			name = "prahaHlavniNadraziLevel16LateBunchedAI idle bound"
		).isEqualTo(IdleWorkWatchdog.boundFor(configured, dwell))
	}

	@Test
	fun `the low-traffic Praha AI idle bound is the model profile's bound`() {
		val (armed, profileBound) = boundsOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_AI)

		assertThat(armed, name = "prahaHlavniNadraziAI idle bound").isEqualTo(profileBound)
	}
}
