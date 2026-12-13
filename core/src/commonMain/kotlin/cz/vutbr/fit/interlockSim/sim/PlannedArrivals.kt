/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.2 (Issue #1590): the planned-arrival seam of ShuntingLoop.
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection

/**
 * One planned train as a [ShuntingLoop] runs it (Issue #1590): it enters at [entry] at [entrySecond],
 * bound for [exit].
 *
 * @property number the train's running number in its timetable; it names the train across runs,
 *   where the run-local train name does not; unique within a plan
 * @property entry name of the entry InOut
 * @property exit name of the exit InOut
 * @property entrySecond simulation second at which the train is queued at [entry], after the arrival
 *   disturbance; a finite, non-negative second, enforced in [init] (a non-finite one would wedge the
 *   generator's hold-until-entry loop, Issue #1590)
 * @property plannedDepartureSecond the timetable's departure from the planned station track, in
 *   simulation seconds: the train does not start from its station track before it (the planned dwell);
 *   a finite second, enforced in [init]
 * @property length train length in meters
 * @property plannedTrack the planned station track, a `Station` platform-track name; `null` plans no stop
 *   (the train runs as an unplanned train: no dwell, no steering)
 * @property minimumDwellSeconds the shortest stand on the station track, in seconds; the train is ready to
 *   depart at max([plannedDepartureSecond], its stand second + this). The category mapping that gives it is
 *   the timetable's, outside `sim/`.
 */
data class PlannedEntry(
	val number: Int,
	val entry: String,
	val exit: String,
	val entrySecond: Double,
	val plannedDepartureSecond: Double,
	val length: Double,
	val plannedTrack: String? = null,
	val minimumDwellSeconds: Double = 0.0
) {
	init {
		require(entrySecond.isFinite() && entrySecond >= 0.0) {
			"Planned train $number: entrySecond must be a finite, non-negative second, was $entrySecond"
		}
		require(plannedDepartureSecond.isFinite()) {
			"Planned train $number: plannedDepartureSecond must be finite, was $plannedDepartureSecond"
		}
	}

	companion object {
		/** The entry-second order with the train number breaking a tie (Issue #1590). */
		val ENTRY_ORDER: Comparator<PlannedEntry> = compareBy<PlannedEntry>({ it.entrySecond }, { it.number })
	}
}

/**
 * The source of a [ShuntingLoop]'s planned entries (Issue #1590). The loop calls [draw] once, on the
 * simulation thread, when its generator starts: the arrival disturbance is drawn there, so one seed
 * gives one event list (`docs/PRAHA_PEAK_TIMETABLE.md`, section 6, condition 1).
 */
fun interface PlannedArrivals {
	/** The planned entries, in any order; the loop queues them in entry-second order. */
	fun draw(): List<PlannedEntry>
}

/**
 * A planned train the loop has queued at its entry InOut (Issue #1590).
 *
 * @property number [PlannedEntry.number]
 * @property trainName the run-local name of the [Train] made for it
 * @property origin the train's entry InOut, as its timetable names it
 * @property destination the train's exit InOut, as its timetable names it
 * @property second simulation second at which it was queued
 */
data class EnteredPlannedTrain(
	val number: Int,
	val trainName: String,
	val origin: String,
	val destination: String,
	val second: Double
)

/**
 * One station track as a planned stop reads it (Issue #1590): its `Station` name and its two signals.
 *
 * @property name the `Station` platform-track name, `k1` to `k9` on the Praha Station variant
 * @property signals the signals at its two ends
 */
internal class StationTrack(
	val name: String,
	val signals: List<DynamicPathSeparator>
)

/**
 * The planned stop of one planned train (Issue #1590; traffic-simulation-expert ruling, decision 7): the train
 * comes to a stand on the first station track whose far signal its front reaches and stands until
 * max([plannedDepartureSecond], stand + [minimumDwellSeconds]).
 *
 * @property number [PlannedEntry.number]
 * @property plannedTrack [PlannedEntry.plannedTrack]
 * @property minimumDwellSeconds [PlannedEntry.minimumDwellSeconds]
 * @property plannedDepartureSecond [PlannedEntry.plannedDepartureSecond]
 * @property stationTracks every station track of the network, by its block
 */
internal class PlannedStop(
	val number: Int,
	val plannedTrack: String,
	val minimumDwellSeconds: Double,
	val plannedDepartureSecond: Double,
	val stationTracks: Map<TrackSection, StationTrack>
)

/** Where a train is in its [PlannedStop] (Issue #1590). */
internal enum class PlannedStopState {
	/** Not yet stood on a station track. */
	PENDING,

	/** Standing; the stop ends at the ready second. */
	DWELLING,

	/** Stood out; the train runs on as any other. */
	DONE
}
