/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.6 (Issue #1644): the static train plan of a Praha timetable run.
 */
package cz.vutbr.fit.interlockSim.timetable

import cz.vutbr.fit.interlockSim.ports.PlannedTrainCategory
import cz.vutbr.fit.interlockSim.ports.PlannedTrainReading
import cz.vutbr.fit.interlockSim.ports.TrainPlan
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Category
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain

/**
 * The static [TrainPlan] of a run of [trains] on the Praha Station variant (Issue #1644): one row per train, keyed by
 * its [PlannedTrain.number], with the planned figures of the timetable only (no arrival disturbance), and
 * [PrahaPeakTimetable.NO_PLATFORM_STATION_TRACKS] as the no-platform set.
 *
 * Called at wiring, once per context, before `run()`; the plan is then passed on as a value.
 */
fun trainPlanOf(trains: List<PlannedTrain>): TrainPlan {
	require(trains.map { it.number }.distinct().size == trains.size) { "Planned train numbers must be unique" }
	return TrainPlan(
		trains.sortedBy { it.number }.associate { it.number to it.toReading() },
		PrahaPeakTimetable.NO_PLATFORM_STATION_TRACKS
	)
}

private fun PlannedTrain.toReading(): PlannedTrainReading =
	PlannedTrainReading(
		trainNumber = number,
		plannedStationTrack = plannedTrack,
		plannedEntrySecond = arrivalSecond,
		plannedDepartureSecond = departureSecond,
		plannedDwellSeconds = departureSecond - arrivalSecond,
		minimumDwellSeconds = minimumDwellSeconds,
		category =
			when (category) {
				Category.EX_EC -> PlannedTrainCategory.EX_EC
				Category.R -> PlannedTrainCategory.R
				Category.OS_SP -> PlannedTrainCategory.OS_SP
			},
		entryInOutName = entry,
		exitInOutName = exit
	)
