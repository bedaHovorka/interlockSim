/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.5 (Issue #1642): the late-and-bunched range on the 16-train level.
 */
package cz.vutbr.fit.interlockSim.timetable

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.sim.PlannedEntry
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Category
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Kind
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Level
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.TimeBasis
import kotlin.random.Random
import kotlin.test.Test

/**
 * The late-and-bunched range (Issue #1642; ruling of the traffic-simulation-expert and the railway-civil-engineer,
 * 2026-12-13, option B: the 16-train level only): 3 trains 300-1200 s late, 1 train 1200-1800 s late, one bunch of 2
 * or 3 consecutive trains of one entry InOut at 120 s with no added delay above 1200 s, the rest on their normal-range
 * draw; then the spacing of #1590.
 */
class LateAndBunchedTest {
	private companion object {
		val SEEDS: LongRange = 0L..199L
		const val HEADWAY: Int = 120
	}

	private val level: List<PlannedTrain> = Level.LEVEL_16.trains

	/** The normal-range draw of every train of the peak for [seed], by train number. */
	private fun normalOf(seed: Long): Map<Int, Int> {
		val all = PrahaPeakTimetable.trains.sortedBy { it.number }
		return all.map { it.number }.zip(ArrivalDisturbance.Normal(seed).lateness(all.size)).toMap()
	}

	/** The arrival of [train] under [lateness], at the earliest second 0. */
	private fun arrival(
		train: PlannedTrain,
		lateness: Int
	): Int = maxOf(0, train.arrivalSecond.toInt() + lateness)

	@Test
	fun everySeedDrawsThreeLateTrainsAndOneLongLateTrainOutsideTheBunch() {
		val broken =
			SEEDS.flatMap { seed ->
				val draw = LateAndBunched(seed).draw()
				val bunched =
					draw.bunch
						?.trainNumbers
						.orEmpty()
						.toSet()
				buildList {
					if (draw.lateTrains.size != LateAndBunched.LATE_GROUP_SIZE) add("seed $seed: ${draw.lateTrains}")
					if (draw.lateTrains.toSet().size != draw.lateTrains.size) add("seed $seed: repeated late train")
					if (draw.longLateTrain in draw.lateTrains) add("seed $seed: long-late train also in the group")
					if ((draw.lateTrains + draw.longLateTrain).any { it in bunched }) add("seed $seed: late train bunched")
					draw.lateTrains.filterNot { draw.lateness.getValue(it) in 300..1200 }.forEach {
						add("seed $seed: train $it ${draw.lateness.getValue(it)} s outside 300-1200 s")
					}
					val long = draw.lateness.getValue(draw.longLateTrain)
					if (long !in 1201..1800) add("seed $seed: long-late train $long s outside (1200, 1800] s")
					if (draw.lateness.keys != Level.LEVEL_16.trainNumbers) add("seed $seed: draw not over the level")
				}
			}

		assertThat(broken, name = "late-group violations").isEmpty()
	}

	@Test
	fun everyBunchIsOnOneEntryInOutAtTheHeadwayWithTheAnchorOnItsNormalDraw() {
		val broken =
			SEEDS.flatMap { seed ->
				val draw = LateAndBunched(seed).draw()
				val normal = normalOf(seed)
				val bunch = draw.bunch ?: return@flatMap emptyList()
				val byNumber = level.associateBy { it.number }
				val trains = bunch.trainNumbers.map { byNumber.getValue(it) }
				val line =
					level.filter { it.entry == bunch.entry }.sortedWith(compareBy({ it.arrivalSecond }, { it.number }))
				val first = line.indexOf(trains.first())
				buildList {
					if (trains.size !in 2..3) add("seed $seed: bunch size ${trains.size}")
					if (trains.any { it.entry != bunch.entry }) add("seed $seed: bunch over two InOuts")
					if (line.subList(first, minOf(line.size, first + trains.size)) != trains) {
						add("seed $seed: bunch trains not consecutive on ${bunch.entry}")
					}
					val anchor = trains.last()
					if (draw.lateness.getValue(anchor.number) != normal.getValue(anchor.number)) {
						add("seed $seed: anchor ${anchor.number} off its normal draw")
					}
					val arrivals = trains.map { arrival(it, draw.lateness.getValue(it.number)) }
					if (arrivals.zipWithNext().any { (a, b) -> b - a != HEADWAY }) add("seed $seed: arrivals $arrivals")
					trains.zip(bunch.addedSeconds).forEach { (train, added) ->
						val moved = draw.lateness.getValue(train.number) - normal.getValue(train.number)
						if (added !in 0..LateAndBunched.BUNCH_MAX_ADDED_SECONDS) add("seed $seed: added $added s")
						if (arrival(train, draw.lateness.getValue(train.number)) < arrival(train, normal.getValue(train.number))) {
							add("seed $seed: train ${train.number} made earlier than its normal draw ($moved s)")
						}
					}
					if (bunch.addedSeconds.all { it == 0 }) add("seed $seed: a bunch that adds nothing")
				}
			}

		assertThat(broken, name = "bunch violations").isEmpty()
	}

	@Test
	fun theTrainsOutsideTheBunchAndTheLateGroupsKeepTheirNormalDraw() {
		val broken =
			SEEDS.flatMap { seed ->
				val draw = LateAndBunched(seed).draw()
				val normal = normalOf(seed)
				val changed = draw.bunch?.trainNumbers.orEmpty() + draw.lateTrains + draw.longLateTrain
				Level.LEVEL_16.trainNumbers
					.filter { it !in changed && draw.lateness.getValue(it) != normal.getValue(it) }
					.map { "seed $seed: train $it" }
			}

		assertThat(broken, name = "trains off their normal draw").isEmpty()
	}

	@Test
	fun theCandidatesFollowTheFixedOrderAndTheSeedPicksOneOfThem() {
		// Seed 0: the candidate list in its fixed order (InOut in constant order, first train, size 2 before 3).
		val normal = normalOf(0L)
		val candidates = LateAndBunched.bunchCandidates(level, normal)
		val order =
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
		val keys = candidates.map { Triple(order.indexOf(it.entry), it.trainNumbers.first(), it.trainNumbers.size) }

		assertThat(keys, name = "candidate order")
			.isEqualTo(keys.sortedWith(compareBy({ it.first }, { it.second }, { it.third })))
		SEEDS.forEach { seed ->
			val draw = LateAndBunched(seed).draw()
			val list = LateAndBunched.bunchCandidates(level, normalOf(seed))
			if (list.isEmpty()) {
				assertThat(draw.bunch, name = "seed $seed bunch").isNull()
			} else {
				assertThat(list.contains(draw.bunch), name = "seed $seed bunch ${draw.bunch} among $list").isEqualTo(true)
			}
		}
	}

	@Test
	fun anEmptyCandidateListGivesNoBunchAndStillTheLateGroups() {
		// Every train on its own entry InOut: no run of two consecutive trains, so no candidate.
		val inOuts =
			listOf(
				PrahaPeakTimetable.N_LIB_1,
				PrahaPeakTimetable.N_LIB_2,
				PrahaPeakTimetable.N_VYS_1,
				PrahaPeakTimetable.N_VYS_2,
				PrahaPeakTimetable.S_VIN_1,
				PrahaPeakTimetable.S_VIN_2
			)
		val trains =
			inOuts.mapIndexed { i, entry ->
				PlannedTrain(
					i + 1,
					"S9",
					Category.OS_SP,
					Kind.THROUGH,
					i * 5,
					1,
					entry,
					PrahaPeakTimetable.S_VRS_1,
					"k5",
					TimeBasis.ESTIMATE
				)
			}
		val normal = trains.associate { it.number to 0 }

		assertThat(LateAndBunched.bunchCandidates(trains, normal), name = "candidates").isEmpty()
		val draw = LateAndBunched.drawOver(trains, normal, Random(1L))
		assertThat(draw.bunch, name = "bunch").isNull()
		assertThat(draw.lateTrains, name = "late group").hasSize(LateAndBunched.LATE_GROUP_SIZE)
		assertThat(draw.lateness.getValue(draw.longLateTrain) in 1201..1800, name = "long-late train").isEqualTo(true)
	}

	@Test
	fun aRunThatWouldNeedMoreThanTwelveHundredSecondsOrAnEarlierTrainIsNoCandidate() {
		fun at(
			number: Int,
			minute: Int
		) = PlannedTrain(
			number,
			"S9",
			Category.OS_SP,
			Kind.THROUGH,
			minute,
			1,
			PrahaPeakTimetable.N_VYS_1,
			PrahaPeakTimetable.S_VRS_1,
			"k5",
			TimeBasis.ESTIMATE
		)
		// 1 at 0 s, 2 at 120 s: already at the headway, adds 0 s: no bunch. 2 and 3 (3 at 1500 s): 1260 s, too far.
		val trains = listOf(at(1, 0), at(2, 2), at(3, 25))
		val zero = trains.associate { it.number to 0 }

		assertThat(LateAndBunched.bunchCandidates(trains, zero), name = "at the headway or too far").isEmpty()
		// Train 1 drawn 300 s late, train 2 on time: train 1 would have to be made early: no candidate.
		assertThat(LateAndBunched.bunchCandidates(trains, zero + (1 to 300)), name = "needs an earlier train").isEmpty()
		// Train 2 drawn 600 s late (at 720 s): (1, 2) moves train 1 by 600 s; (2, 3) moves train 2 by 660 s to 1380 s;
		// (1, 2, 3) would move train 1 by 1260 s: too far.
		val candidates = LateAndBunched.bunchCandidates(trains, zero + (2 to 600))
		assertThat(candidates.map { it.trainNumbers }, name = "candidates").containsExactly(listOf(1, 2), listOf(2, 3))
		assertThat(candidates.map { it.addedSeconds }, name = "added").containsExactly(listOf(600, 0), listOf(660, 0))
	}

	@Test
	fun theEntriesKeepThePlannedOrderTheSpacingAndSecondZeroPerEntryInOut() {
		val broken =
			SEEDS.flatMap { seed ->
				val draw = LateAndBunched(seed).draw()
				val entries = PlannedEntries.ofLateAndBunched(LateAndBunched(seed)).associateBy(PlannedEntry::number)
				level.groupBy { it.entry }.flatMap { (entry, group) ->
					val planned = group.sortedWith(compareBy({ it.arrivalSecond }, { it.number }))
					val seconds = planned.map { entries.getValue(it.number).entrySecond }
					val earliest = planned.map { arrival(it, draw.lateness.getValue(it.number)).toDouble() }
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
		assertThat(PlannedEntries.ofLateAndBunched(LateAndBunched(3L)), name = "level trains")
			.hasSize(Level.LEVEL_16.trains.size)
	}

	@Test
	fun oneSeedGivesOneDrawAndTheNormalRangeIsUnchanged() {
		assertThat(LateAndBunched(5L).draw(), name = "same seed").isEqualTo(LateAndBunched(5L).draw())
		// The normal-range draw of seed 3, pinned before Issue #1642: the late-and-bunched range reuses its generator.
		assertThat(ArrivalDisturbance.Normal(3L).lateness(5), name = "normal draw of seed 3").isEqualTo(NORMAL_SEED_3)
		assertThat(LateAndBunched(0L).draw().bunch, name = "seed 0 has a bunch").isNotNull()
	}
}

/** The first five normal-range draws of seed 3, recorded on the #1643 head before Issue #1642. */
private val NORMAL_SEED_3: List<Int> = listOf(127, 109, 468, 174, 86)
