/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.4 (Issue #1643): data test of the 16-train level of the Praha peak timetable.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsAtLeast
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Level
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain
import kotlin.test.Test

/**
 * Data test of [Level.LEVEL_16] (Goal 9B SP13.4, Issue #1643; owner ruling R46, and R12 since 2026-12-12): the level
 * directly below the peak is a named subset of 16 of the 24 trains of [PrahaPeakTimetable], over the same rows. The
 * list is the railway-civil-engineer's (2026-12-08, recomputed 2026-12-12): the ten trains with a sourced time
 * (1-7, 10, 11, 12), both S7 trains (8, 9) and four estimate turnarounds (13, 16, 18, 23). Runs in `commonTest`
 * (JVM and `linuxX64`).
 */
class PrahaLevel16DataTest {
	private companion object {
		/** The trains of the level (railway-civil-engineer, 2026-12-08). */
		val LEVEL_16: List<Int> = listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 18, 23)

		/** The trains with a time read from PID booklet 221. */
		val SOURCED: List<Int> = listOf(1, 2, 3, 4, 5, 6, 7, 10, 11, 12)

		/** The two S7 trains. */
		val S7: List<Int> = listOf(8, 9)

		/** Trains present at once from the planned windows: the maximum the list gives (13-15 min, 19-21, 42-45). */
		const val MAX_PRESENT_AT_ONCE: Int = 4

		const val NORTH_ENTRIES: Int = 9
		const val SOUTH_ENTRIES: Int = 7

		/** Longest planned dwell of the level: train 18, 25 min, equal to the peak's (the idle-bound term). */
		const val LONGEST_DWELL_SECONDS: Double = 1500.0
	}

	private val level: List<PlannedTrain> = Level.LEVEL_16.trains

	@Test
	fun theLevelIsTheNamedSixteenTrainsInTrainNumberOrder() {
		assertThat(Level.LEVEL_16.trainNumbers.sorted(), name = "train numbers of the level")
			.isEqualTo(LEVEL_16)
		assertThat(level.map { it.number }, name = "rows of the level").isEqualTo(LEVEL_16)
		assertThat(level.map { it.number }, name = "sourced and S7 trains").containsAtLeast(*(SOURCED + S7).toTypedArray())
	}

	@Test
	fun everyRowOfTheLevelIsTheRowOfThePeak() {
		val peak = PrahaPeakTimetable.trains.associateBy { it.number }
		val changed = level.filterNot { it == peak.getValue(it.number) }

		assertThat(changed.map { "#${it.number}" }, name = "rows that differ from the peak").isEmpty()
		assertThat(Level.PEAK.trains, name = "the peak level").isEqualTo(PrahaPeakTimetable.trains)
	}

	@Test
	fun everyEntryInOutOfThePeakKeepsAnEntryAndTheSidesSplitNineToSeven() {
		val peakEntries = PrahaPeakTimetable.trains.map { it.entry }.toSet()

		assertThat(peakEntries - level.map { it.entry }.toSet(), name = "entry InOuts without an entry").isEmpty()
		assertThat(level.count { it.entry.startsWith("N-") }, name = "entries from the north").isEqualTo(NORTH_ENTRIES)
		assertThat(level.count { it.entry.startsWith("S-") }, name = "entries from the south").isEqualTo(SOUTH_ENTRIES)
		assertThat(
			(1..9).map { "k$it" }.filterNot { track -> level.any { it.plannedTrack == track } },
			name = "station tracks the level leaves unused"
		).containsExactly("k2", "k9")
	}

	@Test
	fun atMostFourTrainsArePresentAtOnceFromThePlannedWindows() {
		// Present: from the planned entry to the planned departure; a departure sorts before an arrival at one second.
		val events =
			level
				.flatMap { listOf(it.arrivalSecond to 1, it.departureSecond to -1) }
				.sortedWith(compareBy({ it.first }, { it.second }))
		val peak = events.runningFold(0) { present, event -> present + event.second }.max()

		assertThat(peak, name = "trains present at once").isEqualTo(MAX_PRESENT_AT_ONCE)
	}

	@Test
	fun theLongestPlannedDwellOfTheLevelEqualsThatOfThePeak() {
		assertThat(Level.LEVEL_16.longestPlannedDwellSeconds, name = "level 16").isEqualTo(LONGEST_DWELL_SECONDS)
		assertThat(Level.PEAK.longestPlannedDwellSeconds, name = "peak")
			.isEqualTo(PrahaPeakTimetable.longestPlannedDwellSeconds)
	}
}
