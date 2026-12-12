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

/**
 * One planned train as a [ShuntingLoop] runs it (Issue #1590): it enters at [entry] at [entrySecond],
 * bound for [exit].
 *
 * @property number the train's running number in its timetable; it names the train across runs,
 *   where the run-local train name does not
 * @property entry name of the entry InOut
 * @property exit name of the exit InOut
 * @property entrySecond simulation second at which the train is queued at [entry], after the arrival
 *   disturbance
 * @property plannedDepartureSecond the timetable's departure from the planned station track, in
 *   simulation seconds; carried for the planned dwell, which this value does not enforce
 * @property length train length in meters
 */
data class PlannedEntry(
	val number: Int,
	val entry: String,
	val exit: String,
	val entrySecond: Double,
	val plannedDepartureSecond: Double,
	val length: Double
)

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
