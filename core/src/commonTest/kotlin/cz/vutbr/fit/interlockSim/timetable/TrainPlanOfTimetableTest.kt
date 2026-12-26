/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.6 (Issue #1644): the static train plan equals the timetable it is built from.
 */
package cz.vutbr.fit.interlockSim.timetable

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.ports.PlannedTrainCategory
import cz.vutbr.fit.interlockSim.ports.PlannedTrainReading
import cz.vutbr.fit.interlockSim.ports.TrainPlan
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Category
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Level
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain
import kotlin.test.Test

/**
 * The plan of [trainPlanOf] (Issue #1644) holds the planned figures of each timetable row, row by row and field by
 * field, keyed by the train number; the no-platform set of Praha is `{k9}`; [TrainPlan.EMPTY] is the plan of every
 * other example. Runs on every KMP target.
 */
class TrainPlanOfTimetableTest {
	/** The reading a row must give, written out field by field from [PlannedTrain]. */
	private fun expectedReading(train: PlannedTrain): PlannedTrainReading =
		PlannedTrainReading(
			trainNumber = train.number,
			plannedStationTrack = train.plannedTrack,
			plannedEntrySecond = train.arrivalMinute * 60.0,
			plannedDepartureSecond = (train.arrivalMinute + train.dwellMinutes) * 60.0,
			plannedDwellSeconds = train.dwellMinutes * 60.0,
			minimumDwellSeconds = train.minimumDwellSeconds,
			category =
				when (train.category) {
					Category.EX_EC -> PlannedTrainCategory.EX_EC
					Category.R -> PlannedTrainCategory.R
					Category.OS_SP -> PlannedTrainCategory.OS_SP
				},
			entryInOutName = train.entry,
			exitInOutName = train.exit
		)

	@Test
	fun thePeakPlanEqualsTheTimetableRowByRow() {
		val plan = trainPlanOf(Level.PEAK.trains)

		assertThat(plan.trains.keys.toList(), name = "train numbers").isEqualTo((1..24).toList())
		PrahaPeakTimetable.trains.forEach { train ->
			assertThat(plan.rowOf(train.number), name = "row of train ${train.number}").isEqualTo(expectedReading(train))
		}
	}

	@Test
	fun theLevel16PlanHoldsTheSixteenRowsOnly() {
		val plan = trainPlanOf(Level.LEVEL_16.trains)

		assertThat(plan.trains.keys.toList(), name = "train numbers")
			.containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 18, 23)
		Level.LEVEL_16.trains.forEach { train ->
			assertThat(plan.rowOf(train.number), name = "row of train ${train.number}").isEqualTo(expectedReading(train))
		}
		assertThat(plan.rowOf(14), name = "a peak train outside the level").isNull()
	}

	@Test
	fun theLateAndBunchedPlanIsTheLevel16Plan() {
		assertThat(trainPlanOf(LateAndBunched.LEVEL.trains), name = "late-and-bunched plan")
			.isEqualTo(trainPlanOf(Level.LEVEL_16.trains))
	}

	@Test
	fun theNoPlatformSetOfPrahaIsK9() {
		assertThat(trainPlanOf(Level.PEAK.trains).noPlatformStationTracks, name = "peak").isEqualTo(setOf("k9"))
		assertThat(trainPlanOf(Level.LEVEL_16.trains).noPlatformStationTracks, name = "level 16").isEqualTo(setOf("k9"))
	}

	@Test
	fun thePlannedDwellIsTheDepartureMinusTheEntry() {
		trainPlanOf(Level.PEAK.trains).trains.values.forEach { row ->
			assertThat(row.plannedDwellSeconds, name = "dwell of train ${row.trainNumber}")
				.isEqualTo(row.plannedDepartureSecond - row.plannedEntrySecond)
		}
	}

	@Test
	fun theEmptyPlanHasNoRowAndNoNoPlatformTrack() {
		assertThat(TrainPlan.EMPTY.trains, name = "rows").isEmpty()
		assertThat(TrainPlan.EMPTY.noPlatformStationTracks, name = "no-platform tracks").isEmpty()
		assertThat(TrainPlan.EMPTY.rowOf(1), name = "row of train 1").isNull()
	}

	/**
	 * Issue #1644 review: the plan keeps copies of what it is built from, so a caller that retains a mutable map or
	 * set cannot change plan state behind the holder's back after the init check ran — [TrainPlan.rowOf] keeps the
	 * row the check validated, and a later mutation can never make a key and its row disagree.
	 */
	@Test
	fun thePlanKeepsCollectionsItsCallerCannotChange() {
		val source =
			mutableMapOf(3 to expectedReading(PrahaPeakTimetable.trains[2]), 1 to expectedReading(PrahaPeakTimetable.trains[0]))
		val noPlatform = mutableSetOf("k9")
		val plan = TrainPlan(source, noPlatform)

		assertThat(plan.rowOf(1), name = "row before the caller mutates the source")
			.isEqualTo(expectedReading(PrahaPeakTimetable.trains[0]))

		source.clear()
		noPlatform.clear()

		assertThat(plan.rowOf(1), name = "row after the caller cleared the source")
			.isEqualTo(expectedReading(PrahaPeakTimetable.trains[0]))
		assertThat(plan.noPlatformStationTracks, name = "no-platform set is a copy").isEqualTo(setOf("k9"))
	}
}
