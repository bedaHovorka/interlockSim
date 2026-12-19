/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

/**
 * The static train plan of one run (Issue #1644, Goal 9B SP13.6; open point O-c of #1488): the planned figures of each
 * timetable train, an immutable value input of the route cost of #1443 part (a). It holds value types only (#1467 §2).
 *
 * Built once, at wiring, from the timetable of the run (`timetable.trainPlanOf`), before `run()`; never rebuilt per
 * tick and never part of the per-tick snapshot ([DispatchLoopSnapshot]), like the [RouteTable]. It is a value of its
 * own, held by [TrainPlanHolder], not a field of the route table. It holds planned figures only: the arrival
 * disturbance of the seed is never in it, actual lateness is read from the snapshot.
 *
 * An example that runs no timetable has [EMPTY]: no row and no no-platform track, so (#1488 §3) the cost terms that
 * read the plan are zero.
 *
 * The plan reaches the LLM only through the cost (agent-architect ruling, 2026-12-12): no cycle-message or
 * system-prompt renderer reads it.
 *
 * @property trains the row of each train, keyed by its timetable train number ([PlannedTrainReading.trainNumber]), in
 *   train-number order
 * @property noPlatformStationTracks the station tracks without a platform, by their `Station` platform-track name
 *   (Praha: `k9`, which `Station.platformTracks` lists but which has no platform edge)
 */
class TrainPlan(
	trains: Map<Int, PlannedTrainReading>,
	noPlatformStationTracks: Set<String>
) {
	/**
	 * The rows, copied from the constructor argument. The holder publishes the plan across threads, so it keeps
	 * only collections its callers can no longer change behind its back: a mutable map passed by mistake cannot
	 * invalidate [rowOf] or slip in a row that breaks the key agreement, and the init check below validates the
	 * copy that is actually kept.
	 */
	val trains: Map<Int, PlannedTrainReading> = trains.toMap()

	/** The no-platform tracks, copied for the same reason ([trains]). */
	val noPlatformStationTracks: Set<String> = noPlatformStationTracks.toSet()

	init {
		trains.forEach { (number, row) ->
			require(number == row.trainNumber) { "Plan row $number holds train ${row.trainNumber}" }
		}
	}

	/** The row of the train with timetable number [trainNumber], or `null` when the plan has no such train. */
	fun rowOf(trainNumber: Int): PlannedTrainReading? = trains[trainNumber]

	override fun equals(other: Any?): Boolean =
		other is TrainPlan && other.trains == trains && other.noPlatformStationTracks == noPlatformStationTracks

	override fun hashCode(): Int = 31 * trains.hashCode() + noPlatformStationTracks.hashCode()

	override fun toString(): String =
		"TrainPlan(trains=${
			trains.map { "${it.key}: ${it.value.plannedStationTrack}" }.joinToString(prefix = "[", postfix = "]")
		}, noPlatformStationTracks=$noPlatformStationTracks)"

	companion object {
		/** The plan of every example that runs no timetable. */
		val EMPTY: TrainPlan = TrainPlan(emptyMap(), emptySet())
	}
}

/**
 * The planned figures of one timetable train (Issue #1644), the fields #1488 §4 reads.
 *
 * @property trainNumber the train number of the timetable (*číslo vlaku*), the key of the plan
 * @property plannedStationTrack the planned station track, a `Station` platform-track name, as the route table names it
 * @property plannedEntrySecond the planned entry second at the entry InOut, before any disturbance
 * @property plannedDepartureSecond the planned departure second from [plannedStationTrack]
 * @property plannedDwellSeconds the planned dwell of the row, [plannedDepartureSecond] minus [plannedEntrySecond]: the
 *   time the plan occupies the track (the cost's Dᵢ)
 * @property minimumDwellSeconds the shortest stand on the station track (Issue #1590): a late train stays
 *   max(planned departure, stand + this) − stand
 * @property category the category the cost scales a train's seconds by (#1488 §3)
 * @property entryInOutName the entry InOut
 * @property exitInOutName the timetabled exit InOut
 */
data class PlannedTrainReading(
	val trainNumber: Int,
	val plannedStationTrack: String,
	val plannedEntrySecond: Double,
	val plannedDepartureSecond: Double,
	val plannedDwellSeconds: Double,
	val minimumDwellSeconds: Double,
	val category: PlannedTrainCategory,
	val entryInOutName: String,
	val exitInOutName: String
)

/** The category of a planned train as the public timetable states it (Issue #1644). */
enum class PlannedTrainCategory {
	/** Long-distance: Ex, EC. */
	EX_EC,

	/** Fast regional: R. */
	R,

	/** Regional: Os, Sp. */
	OS_SP
}
