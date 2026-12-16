/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.2 (Issue #1590): the arrival disturbance of a planned timetable.
 */
package cz.vutbr.fit.interlockSim.timetable

import cz.vutbr.fit.interlockSim.sim.PlannedEntry
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain
import kotlin.random.Random

/**
 * How late (or early) each planned train reaches its entry InOut (Issue #1590; seed ruling of #1447):
 * the timetable is fixed, a traffic seed varies only this. `docs/PRAHA_PEAK_TIMETABLE.md`, section 6,
 * holds the ranges.
 */
sealed interface ArrivalDisturbance {
	/**
	 * The lateness of the first [count] trains in train-number order, in whole seconds; negative is
	 * early. Drawing fewer trains gives a prefix of drawing more.
	 */
	fun lateness(count: Int): List<Int>

	/** No disturbance: every train enters at its planned time (section 6, condition 2). */
	data object None : ArrivalDisturbance {
		override fun lateness(count: Int): List<Int> = List(count) { 0 }
	}

	/**
	 * The normal range (ruling of the railway-civil-engineer, 2026-12-08; estimates, domain practice):
	 * one draw per train, in train-number order, from one generator seeded with [seed]:
	 * [EARLY_SHARE] early, uniform on [[EARLY_MIN_SECONDS], 0) s; [ON_TIME_SHARE] uniform on
	 * [0, [ON_TIME_MAX_SECONDS]] s; the rest uniform on ([ON_TIME_MAX_SECONDS], [LATE_MAX_SECONDS]] s.
	 * About 89 % are within 5 min (ČD, section 6: 88.8-89.8 %).
	 */
	data class Normal(
		val seed: Long
	) : ArrivalDisturbance {
		override fun lateness(count: Int): List<Int> = draw(Random(seed), count)

		internal companion object {
			/**
			 * [count] normal-range draws from [random], in train-number order. The late-and-bunched range
			 * ([LateAndBunched], Issue #1642) makes these draws first and then goes on with the same generator.
			 */
			fun draw(
				random: Random,
				count: Int
			): List<Int> =
				List(count) {
					val band = random.nextDouble()
					when {
						band < EARLY_SHARE -> random.nextInt(EARLY_MIN_SECONDS, 0)
						band < EARLY_SHARE + ON_TIME_SHARE -> random.nextInt(0, ON_TIME_MAX_SECONDS + 1)
						else -> random.nextInt(ON_TIME_MAX_SECONDS + 1, LATE_MAX_SECONDS + 1)
					}
				}
		}
	}

	companion object {
		/** Share of early trains in the normal range. */
		const val EARLY_SHARE: Double = 0.10

		/** Share of trains 0 to [ON_TIME_MAX_SECONDS] late in the normal range. */
		const val ON_TIME_SHARE: Double = 0.75

		/** Earliest arrival of the normal range, in seconds (at most one minute early). */
		const val EARLY_MIN_SECONDS: Int = -60

		/** Upper bound of the on-time band of the normal range, in seconds. */
		const val ON_TIME_MAX_SECONDS: Int = 180

		/** Latest arrival of the normal range, in seconds. */
		const val LATE_MAX_SECONDS: Int = 600
	}
}

/**
 * The planned entries of a timetable under an [ArrivalDisturbance] (Issue #1590).
 */
object PlannedEntries {
	/**
	 * Smallest time between two entries at one entry InOut, in seconds (ruling of the
	 * railway-civil-engineer, 2026-12-08). The smallest planned spacing of the peak timetable is
	 * 120 s, so the no-disturbance run is untouched.
	 */
	const val MIN_ENTRY_SPACING_SECONDS: Double = 120.0

	/** The entries of [trains] under [disturbance], in entry-second order (a tie by train number). */
	fun of(
		trains: List<PlannedTrain>,
		disturbance: ArrivalDisturbance
	): List<PlannedEntry> {
		val byNumber = trains.sortedBy { it.number }
		return spaced(byNumber, disturbance.lateness(byNumber.size))
	}

	/**
	 * The entries of the timetable [level] under [disturbance] (Issue #1643; ruling of the railway-civil-engineer and
	 * the traffic-simulation-expert, 2026-12-12): the draws are made for all trains of [PrahaPeakTimetable] in
	 * train-number order, as for the peak, the trains outside [level] are then dropped, and only then does the spacing
	 * run over the level. So a train has the same draw at every level for one disturbance.
	 */
	fun ofLevel(
		level: PrahaPeakTimetable.Level,
		disturbance: ArrivalDisturbance
	): List<PlannedEntry> {
		val byNumber = PrahaPeakTimetable.trains.sortedBy { it.number }
		val numbers = level.trainNumbers
		val kept = byNumber.zip(disturbance.lateness(byNumber.size)).filter { (train, _) -> train.number in numbers }
		return spaced(kept.map { it.first }, kept.map { it.second })
	}

	/**
	 * The entries of the 16-train level under the late-and-bunched range [disturbance] (Issue #1642): the lateness of
	 * [LateAndBunched.draw], then the same spacing as every other range.
	 */
	fun ofLateAndBunched(disturbance: LateAndBunched): List<PlannedEntry> {
		val trains = LateAndBunched.LEVEL.trains
		val lateness = disturbance.draw().lateness
		return spaced(trains, trains.map { lateness.getValue(it.number) })
	}

	/**
	 * Applies [lateness] (one value per train of [trains], in the same order) and then the rules per
	 * entry InOut: the trains keep their planned order (no overtaking on a line track) and enter at
	 * least [MIN_ENTRY_SPACING_SECONDS] apart; a train that breaks this moves later; no train enters
	 * before second 0. A repeated [PlannedTrain.number] would silently share one drawn lateness value,
	 * so it is rejected before the draw is keyed by the number.
	 */
	internal fun spaced(
		trains: List<PlannedTrain>,
		lateness: List<Int>
	): List<PlannedEntry> {
		require(lateness.size == trains.size) { "One lateness per train: ${lateness.size} for ${trains.size} trains" }
		val duplicateNumbers = trains.groupBy { it.number }.filterValues { it.size > 1 }.keys
		require(duplicateNumbers.isEmpty()) {
			"Planned train numbers must be unique, found these more than once: ${duplicateNumbers.joinToString(", ")}"
		}
		val drawn = trains.mapIndexed { index, train -> train.number to lateness[index] }.toMap()
		return trains
			.groupBy { it.entry }
			.values
			.flatMap { line ->
				var previous: Double? = null
				line.sortedWith(compareBy({ it.arrivalSecond }, { it.number })).map { train ->
					val earliest = maxOf(0.0, train.arrivalSecond + drawn.getValue(train.number))
					val second = previous?.let { maxOf(earliest, it + MIN_ENTRY_SPACING_SECONDS) } ?: earliest
					previous = second
					PlannedEntry(
						train.number,
						train.entry,
						train.exit,
						second,
						train.departureSecond,
						train.length,
						plannedTrack = train.plannedTrack,
						minimumDwellSeconds = train.minimumDwellSeconds
					)
				}
			}.sortedWith(PlannedEntry.ENTRY_ORDER)
	}
}
