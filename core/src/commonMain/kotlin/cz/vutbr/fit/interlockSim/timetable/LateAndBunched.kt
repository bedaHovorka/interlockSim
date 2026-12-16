/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.5 (Issue #1642): the late-and-bunched arrival range on the 16-train level.
 */
package cz.vutbr.fit.interlockSim.timetable

import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.random.Random

private val logger = KotlinLogging.logger {}

/**
 * The late-and-bunched range of owner ruling R13 (Issue #1642) on the 16-train level [LEVEL]: the same trains,
 * planned times, InOut pairs, station tracks and categories, with these arrivals (ruling of the
 * traffic-simulation-expert and the railway-civil-engineer, 2026-12-13, option B; R12 replaces the issue's "scaled
 * peak only"):
 *
 * - **a bunch:** 2 or 3 consecutive trains of one entry InOut; the last (the anchor) keeps its normal-range draw and
 *   each earlier one is moved later to arrive [BUNCH_HEADWAY_SECONDS] ahead of the next. A candidate is valid only if
 *   no moved train gains more than [BUNCH_MAX_ADDED_SECONDS], none is made earlier than its normal draw and at least
 *   one gains more than 0 s;
 * - [LATE_GROUP_SIZE] trains [LATE_MIN_SECONDS]..[LATE_MAX_SECONDS] s late and one train
 *   ([LATE_MAX_SECONDS], [LONG_LATE_MAX_SECONDS]] s late: 4 of 16 = 25 %, inside the 20-30 % of the #1447 seed ruling;
 *   no late train is in the bunch;
 * - every other train on its normal-range draw ([ArrivalDisturbance.Normal]).
 *
 * **Draw order.** One generator, `Random(seed)`, makes every draw, in this order:
 * 1. the normal-range draw of all 24 trains of [PrahaPeakTimetable] in train-number order, exactly as
 *    [ArrivalDisturbance.Normal] makes it, so each train outside the changed groups keeps its normal-arm draw;
 * 2. the trains outside [LEVEL] are dropped;
 * 3. over the 16 trains only: the bunch candidates in their fixed order ([bunchCandidates]) and one pick among them
 *    (none if the list is empty: no draw is made and one INFO line says so); then the [LATE_GROUP_SIZE] trains of the
 *    late group, one pick each from the trains outside the bunch in train-number order, and their lateness in
 *    train-number order; then the long-late train from the trains that remain, and its lateness;
 * 4. the spacing of [PlannedEntries] (planned order kept, [PlannedEntries.MIN_ENTRY_SPACING_SECONDS] per entry InOut,
 *   no entry before second 0).
 *
 * Whole seconds; drawn on the simulation thread when the loop's generator starts ([PlannedEntries.ofLateAndBunched]).
 *
 * @property seed the traffic seed
 * @since Issue #1642 (Goal 9B SP13.5)
 */
data class LateAndBunched(
	val seed: Long
) {
	/** The draw of this seed over [LEVEL]. */
	fun draw(): Draw {
		val random = Random(seed)
		val all = PrahaPeakTimetable.trains.sortedBy { it.number }
		val normal = all.map { it.number }.zip(ArrivalDisturbance.Normal.draw(random, all.size)).toMap()
		return drawOver(LEVEL.trains, normal, random)
	}

	/**
	 * One bunch: [trainNumbers] in planned order on [entry], the anchor last; [addedSeconds] is what each train gains
	 * over its normal-range draw (0 for the anchor).
	 */
	data class Bunch(
		val entry: String,
		val trainNumbers: List<Int>,
		val addedSeconds: List<Int>
	)

	/**
	 * The result of a draw: [lateness] per train number of the level, the [bunch] (`null`: no valid candidate), the
	 * [lateTrains] of the late group in train-number order, and the [longLateTrain].
	 */
	data class Draw(
		val lateness: Map<Int, Int>,
		val bunch: Bunch?,
		val lateTrains: List<Int>,
		val longLateTrain: Int
	)

	companion object {
		/** The level this range is ruled for (R12, Issue #1642 ruling of 2026-12-13). */
		val LEVEL: PrahaPeakTimetable.Level = PrahaPeakTimetable.Level.LEVEL_16

		/** Trains of the 300-1200 s group. */
		const val LATE_GROUP_SIZE: Int = 3

		/** Smallest lateness of the late group, in seconds. */
		const val LATE_MIN_SECONDS: Int = 300

		/** Largest lateness of the late group, in seconds; the long-late train is later than this. */
		const val LATE_MAX_SECONDS: Int = 1200

		/** Largest lateness of the long-late train, in seconds. */
		const val LONG_LATE_MAX_SECONDS: Int = 1800

		/** Time between two bunched trains at their entry InOut: the spacing of #1590. */
		const val BUNCH_HEADWAY_SECONDS: Int = 120

		/** Largest delay a bunch may add to one train, in seconds. */
		const val BUNCH_MAX_ADDED_SECONDS: Int = 1200

		/** The bunch sizes, in candidate order (2 before 3). */
		private val BUNCH_SIZES = listOf(2, 3)

		/** The InOuts in the order of the [PrahaPeakTimetable] constants: the first key of the candidate order. */
		private val INOUT_ORDER =
			listOf(
				PrahaPeakTimetable.N_LIB_1,
				PrahaPeakTimetable.N_LIB_2,
				PrahaPeakTimetable.N_VYS_1,
				PrahaPeakTimetable.N_VYS_2,
				PrahaPeakTimetable.N_BYPASS,
				PrahaPeakTimetable.S_VIN_1,
				PrahaPeakTimetable.S_VIN_2,
				PrahaPeakTimetable.S_VRS_1,
				PrahaPeakTimetable.S_VRS_2,
				PrahaPeakTimetable.S_VRS_3,
				PrahaPeakTimetable.S_BYPASS
			)

		/**
		 * Step 3 of the draw order over [trains] (train-number order) with their [normal] draws, from [random] after
		 * the normal-range draws.
		 */
		internal fun drawOver(
			trains: List<PlannedTrain>,
			normal: Map<Int, Int>,
			random: Random
		): Draw {
			val candidates = bunchCandidates(trains, normal)
			val bunch =
				if (candidates.isEmpty()) {
					logger.info { "Late-and-bunched range: no valid bunch candidate, no bunch is formed" }
					null
				} else {
					candidates[random.nextInt(candidates.size)]
				}
			val lateness = trains.associate { it.number to normal.getValue(it.number) }.toMutableMap()
			val byNumber = trains.associateBy { it.number }
			bunch?.trainNumbers?.zip(bunch.addedSeconds)?.filter { it.second > 0 }?.forEach { (number, added) ->
				// The moved train arrives at its normal arrival (at the earliest second 0) plus the added delay.
				val planned = byNumber.getValue(number).arrivalSecond.toInt()
				lateness[number] = maxOf(0, planned + lateness.getValue(number)) + added - planned
			}
			val pool = trains.map { it.number }.filterNot { bunch?.trainNumbers?.contains(it) == true }.toMutableList()
			val late = List(LATE_GROUP_SIZE) { pool.removeAt(random.nextInt(pool.size)) }.sorted()
			late.forEach { lateness[it] = random.nextInt(LATE_MIN_SECONDS, LATE_MAX_SECONDS + 1) }
			val longLate = pool.removeAt(random.nextInt(pool.size))
			lateness[longLate] = random.nextInt(LATE_MAX_SECONDS + 1, LONG_LATE_MAX_SECONDS + 1)
			return Draw(lateness.toMap(), bunch, late, longLate)
		}

		/**
		 * The valid bunches of [trains] under their [normal] draws, in the fixed order: entry InOut in
		 * [PrahaPeakTimetable] constant order, then the first train of the run in planned order, then size 2 before
		 * 3. Arrivals are compared at the earliest at second 0, as the spacing places them.
		 */
		internal fun bunchCandidates(
			trains: List<PlannedTrain>,
			normal: Map<Int, Int>
		): List<Bunch> =
			INOUT_ORDER.flatMap { inOut ->
				val line = trains.filter { it.entry == inOut }.sortedWith(compareBy({ it.arrivalSecond }, { it.number }))
				line.indices.flatMap { first ->
					BUNCH_SIZES
						.filter { first + it <= line.size }
						.mapNotNull { size -> candidate(inOut, line.subList(first, first + size), normal) }
				}
			}

		private fun candidate(
			entry: String,
			run: List<PlannedTrain>,
			normal: Map<Int, Int>
		): Bunch? {
			fun arrival(train: PlannedTrain): Int = maxOf(0, train.arrivalSecond.toInt() + normal.getValue(train.number))
			var target = arrival(run.last())
			val added = mutableListOf(0)
			for (train in run.dropLast(1).asReversed()) {
				target -= BUNCH_HEADWAY_SECONDS
				added.add(0, target - arrival(train))
			}
			val valid = added.all { it in 0..BUNCH_MAX_ADDED_SECONDS } && added.any { it > 0 }
			return if (valid) Bunch(entry, run.map { it.number }, added) else null
		}
	}
}
