/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import kotlin.test.Test

/**
 * The railway-civil-engineer note on #1485 as a tripwire: the idle bound of the watchdog's idle-work trigger is
 * longer than the longest planned dwell of the #1489 Praha timetable plus the longest measured journey, so a
 * correct give-way behind a dwelling train never ends the run as `DISPATCHER_IDLE` (ruling R2).
 */
class IdleBoundCoversPrahaDwellTest {
	@Test
	fun `the default bound covers the longest Praha dwell plus the longest measured journey`() {
		val longestDwell = PrahaPeakTimetable.trains.maxOf { it.dwellSeconds }

		assertThat(IdleWorkWatchdog.boundFor(IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS, longestDwell))
			.isGreaterThan(longestDwell + LONGEST_MEASURED_PRAHA_JOURNEY_SECONDS)
	}

	private companion object {
		/** The longest whole no-dwell journey measured on the Praha model (seeds 1366 and 1; ruling R1 evidence). */
		const val LONGEST_MEASURED_PRAHA_JOURNEY_SECONDS = 70.0
	}
}
