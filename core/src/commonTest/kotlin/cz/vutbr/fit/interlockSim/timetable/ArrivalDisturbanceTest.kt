/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.2 (Issue #1590): the arrival disturbance of the Praha peak timetable.
 */
package cz.vutbr.fit.interlockSim.timetable

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isBetween
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.sim.PlannedEntry
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Category
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Kind
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.TimeBasis
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The normal range of the arrival disturbance (railway-civil-engineer ruling of 2026-12-08 on #1590):
 * one draw per train, in train-number order, from one generator: 10 % early on [-60, 0) s, 75 % on
 * [0, 180] s, 15 % on (180, 600] s, whole seconds. Then per entry InOut the trains keep their
 * planned order and enter at least 120 s apart, and no train enters before second 0. The
 * no-disturbance setting reproduces the timetable.
 */
class ArrivalDisturbanceTest {
	private companion object {
		val SEEDS: LongRange = 0L..199L
		const val SHARE_TOLERANCE: Double = 0.02
		const val EARLY_SHARE: Double = 0.10
		const val ON_TIME_SHARE: Double = 0.75
		const val LATE_SHARE: Double = 0.15

		/** ČD punctuality within 5 min, section 6 of `docs/PRAHA_PEAK_TIMETABLE.md`: 88.8 % to 89.8 %. */
		const val WITHIN_FIVE_MINUTES_MIN: Double = 0.87
		const val WITHIN_FIVE_MINUTES_MAX: Double = 0.91
		const val FIVE_MINUTES: Int = 300
	}

	private val trains: List<PlannedTrain> = PrahaPeakTimetable.trains

	private fun train(
		number: Int,
		arrivalMinute: Int,
		entry: String
	): PlannedTrain =
		PlannedTrain(
			number,
			"S9",
			Category.OS_SP,
			Kind.THROUGH,
			arrivalMinute,
			1,
			entry,
			PrahaPeakTimetable.S_VRS_1,
			"k5",
			TimeBasis.ESTIMATE
		)

	@Test
	fun theNoDisturbanceSettingReproducesTheTimetableTrainByTrain() {
		val entries = PlannedEntries.of(trains, ArrivalDisturbance.None).sortedBy { it.number }

		assertThat(entries.map { it.number }, name = "train numbers").isEqualTo(trains.map { it.number })
		assertThat(entries.map { it.entrySecond }, name = "entry seconds").isEqualTo(trains.map { it.arrivalSecond })
		assertThat(entries.map { it.entry to it.exit }, name = "InOut pairs").isEqualTo(trains.map { it.entry to it.exit })
		assertThat(entries.map { it.plannedDepartureSecond }, name = "planned departures")
			.isEqualTo(trains.map { it.departureSecond })
		assertThat(entries.map { it.length }.distinct(), name = "lengths").containsExactly(PrahaPeakTimetable.TRAIN_LENGTH)
	}

	@Test
	fun entriesComeInEntryTimeOrderWithTheTrainNumberBreakingATie() {
		val entries = PlannedEntries.of(trains, ArrivalDisturbance.None)

		assertThat(entries.map { it.entrySecond to it.number }, name = "entry order")
			.isEqualTo(entries.map { it.entrySecond to it.number }.sortedWith(compareBy({ it.first }, { it.second })))
	}

	@Test
	fun theNormalDrawsHaveTheRuledSharesAndBounds() {
		val draws = SEEDS.flatMap { ArrivalDisturbance.Normal(it).lateness(trains.size) }
		val early = draws.filter { it < 0 }
		val onTime = draws.filter { it in 0..ArrivalDisturbance.ON_TIME_MAX_SECONDS }
		val late = draws.filter { it > ArrivalDisturbance.ON_TIME_MAX_SECONDS }

		assertThat(early.filterNot { it >= ArrivalDisturbance.EARLY_MIN_SECONDS }, name = "draws too early").isEmpty()
		assertThat(late.filterNot { it <= ArrivalDisturbance.LATE_MAX_SECONDS }, name = "draws too late").isEmpty()
		assertThat(early.size.toDouble() / draws.size, name = "early share")
			.isBetween(EARLY_SHARE - SHARE_TOLERANCE, EARLY_SHARE + SHARE_TOLERANCE)
		assertThat(onTime.size.toDouble() / draws.size, name = "on-time share")
			.isBetween(ON_TIME_SHARE - SHARE_TOLERANCE, ON_TIME_SHARE + SHARE_TOLERANCE)
		assertThat(late.size.toDouble() / draws.size, name = "late share")
			.isBetween(LATE_SHARE - SHARE_TOLERANCE, LATE_SHARE + SHARE_TOLERANCE)
		assertThat(draws.count { it <= FIVE_MINUTES }.toDouble() / draws.size, name = "within 5 min")
			.isBetween(WITHIN_FIVE_MINUTES_MIN, WITHIN_FIVE_MINUTES_MAX)
	}

	@Test
	fun theDrawsRunInTrainNumberOrderFromOneGenerator() {
		val all = ArrivalDisturbance.Normal(7L).lateness(trains.size)

		assertThat(ArrivalDisturbance.Normal(7L).lateness(10), name = "first ten draws").isEqualTo(all.take(10))
		assertThat(ArrivalDisturbance.Normal(7L).lateness(trains.size), name = "same seed").isEqualTo(all)
		assertThat(ArrivalDisturbance.Normal(8L).lateness(trains.size), name = "another seed").isNotEqualTo(all)
		assertThat(ArrivalDisturbance.None.lateness(3), name = "no disturbance").containsExactly(0, 0, 0)
	}

	@Test
	fun aTrainThatBreaksTheSpacingMovesLaterAndKeepsItsPlace() {
		val a = PrahaPeakTimetable.N_VYS_1
		val b = PrahaPeakTimetable.N_VYS_2
		val list = listOf(train(1, 0, a), train(2, 2, a), train(3, 2, b))

		val entries = PlannedEntries.spaced(list, listOf(100, 0, -60)).associateBy(PlannedEntry::number)

		assertThat(entries.getValue(1).entrySecond, name = "train 1, 100 s late").isEqualTo(100.0)
		assertThat(entries.getValue(2).entrySecond, name = "train 2, kept behind train 1 by 120 s").isEqualTo(220.0)
		assertThat(entries.getValue(3).entrySecond, name = "train 3, another entry, 60 s early").isEqualTo(60.0)
	}

	/**
	 * The draw rule of a level (Issue #1643; railway-civil-engineer and traffic-simulation-expert, 2026-12-12): the
	 * draws are made for all 24 trains in train-number order, the trains outside the level are dropped, and only then
	 * does the spacing run over the level. So a train has the same draw at both levels for a seed.
	 */
	@Test
	fun aLevelTakesThePeakDrawsDropsTheOtherTrainsAndThenSpaces() {
		val level = PrahaPeakTimetable.Level.LEVEL_16
		SEEDS.take(30).forEach { seed ->
			val lateness = ArrivalDisturbance.Normal(seed).lateness(trains.size)
			val kept = trains.indices.filter { trains[it].number in level.trainNumbers }

			assertThat(PlannedEntries.ofLevel(level, ArrivalDisturbance.Normal(seed)), name = "level 16, seed $seed")
				.isEqualTo(PlannedEntries.spaced(kept.map { trains[it] }, kept.map { lateness[it] }))
		}
		assertThat(PlannedEntries.ofLevel(PrahaPeakTimetable.Level.PEAK, ArrivalDisturbance.Normal(3L)), name = "peak")
			.isEqualTo(PlannedEntries.of(trains, ArrivalDisturbance.Normal(3L)))
	}

	@Test
	fun withNoDisturbanceTheLevelEntriesAreItsRowsAtTheirPlannedTimes() {
		val level = PrahaPeakTimetable.Level.LEVEL_16
		val entries = PlannedEntries.ofLevel(level, ArrivalDisturbance.None).sortedBy { it.number }

		assertThat(entries.map { it.number to it.entrySecond }, name = "level 16 entries")
			.isEqualTo(level.trains.map { it.number to it.arrivalSecond })
	}

	@Test
	fun noTrainEntersBeforeSecondZero() {
		val entries = PlannedEntries.spaced(listOf(train(1, 0, PrahaPeakTimetable.N_VYS_1)), listOf(-60))

		assertThat(entries.single().entrySecond, name = "early train planned at second 0").isEqualTo(0.0)
	}

	@Test
	fun everySeedKeepsThePlannedOrderAndTheSpacingPerEntryInOut() {
		val broken =
			SEEDS.flatMap { seed ->
				val lateness = ArrivalDisturbance.Normal(seed).lateness(trains.size)
				val entries = PlannedEntries.of(trains, ArrivalDisturbance.Normal(seed)).associateBy(PlannedEntry::number)
				trains.groupBy { it.entry }.flatMap { (entry, group) ->
					val planned = group.sortedWith(compareBy({ it.arrivalSecond }, { it.number }))
					val seconds = planned.map { entries.getValue(it.number).entrySecond }
					val earliest = planned.map { maxOf(0.0, it.arrivalSecond + lateness[it.number - 1]) }
					buildList {
						if (seconds.any { it < 0.0 }) add("seed $seed $entry: entry before second 0")
						if (seconds.zip(earliest).any { (s, e) -> s < e }) add("seed $seed $entry: entry before its draw")
						seconds.zipWithNext().filter { (x, y) -> y - x < PlannedEntries.MIN_ENTRY_SPACING_SECONDS }.forEach {
							add("seed $seed $entry: entries $it closer than the spacing or out of planned order")
						}
					}
				}
			}

		assertThat(broken, name = "spacing or order violations").isEmpty()
	}

	/** The draw and the planned dwell (PR 2) key on [PlannedTrain.number]; a repeated number would silently share one draw. */
	@Test
	fun aTimetableWithRepeatedTrainNumbersIsRejected() {
		val repeated = listOf(train(1, 0, "N-Vys-1"), train(1, 4, "N-Vys-1"))

		val failure = assertFailsWith<IllegalArgumentException> { PlannedEntries.of(repeated, ArrivalDisturbance.None) }

		assertThat(failure.message, name = "message")
			.isEqualTo("Planned train numbers must be unique, found these more than once: 1")
	}
}
