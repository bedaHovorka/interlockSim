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
 * The capacity of a station per through route (Issue #1640, Goal 9B SP13.8; #1447 "Capacity per line and usable
 * length"): for every ordered pair of InOuts, the station tracks a switch-legal route of the pair crosses, and how
 * many of them a train of [trainLengthMetres] can stand on. It replaces no figure: `Station.topologyCapacity` stays
 * the track count, and this value says "4 tracks in the station, 1 for this route".
 *
 * Built once, at wiring, by `context.navigation.throughRouteCapacityOf`, before `run()`; never per tick, never part of
 * the per-tick snapshot ([DispatchLoopSnapshot]), and not shown to the LLM in Order 8 (agent-architect ruling,
 * 2026-12-15: it reaches the LLM through the route cost of #1443 part (a)). Value types only (#1467 §2).
 *
 * The keys are the ones of `RouteTable.throughRoutes`: **every** ordered InOut pair with `from != to`, in
 * `(fromName, toName)` order. A pair without a switch-legal route has an empty reach and capacity 0, so a lookup of a
 * pair a train used never fails and never guesses.
 *
 * **Usable length** (*užitečná délka koleje*) is the length of the station-track block between its two bounding
 * signals. No fouling-point (*námezník*) or overrun margin is modelled; that is a stated simplification. A track is
 * usable for a train when its usable length is at least the train length.
 *
 * @property trainLengthMetres the train length the capacities are counted for
 * @property stationTracks every station track (`Station.platformTracks`), in `Station` order
 * @property pairs the capacity of every ordered InOut pair, in `(fromName, toName)` order
 */
@ConsistentCopyVisibility
data class ThroughRouteCapacity private constructor(
	val trainLengthMetres: Double,
	val stationTracks: List<StationTrackLength>,
	val pairs: Map<RoutePair, PairCapacity>
) {
	/** The capacity of the through route from [fromName] to [toName], or `null` when the pair is not tabled. */
	fun pairOf(
		fromName: String,
		toName: String
	): PairCapacity? = pairs[RoutePair(fromName, toName)]

	/**
	 * The per-entry figure, derived: the station tracks reachable from [entryName] towards any exit, in `Station`
	 * order. A train counts only the tracks of its own pair; the union over-reports for a single train.
	 */
	fun entryUnion(entryName: String): List<String> {
		val reached =
			pairs
				.filterKeys { it.fromName == entryName }
				.values
				.flatMapTo(mutableSetOf()) { it.reachableStationTracks }
		return stationTracks.map { it.name }.filter { it in reached }
	}

	companion object {
		/** No station track and no pair: the value of a run that installed none. */
		val EMPTY: ThroughRouteCapacity = ThroughRouteCapacity(0.0, emptyList(), emptyMap())

		/**
		 * The value for a train of [trainLengthMetres] over [stationTracks], with [reach] the reachable station-track
		 * names of each ordered pair. The reach is put into `Station` order and the pairs into `(fromName, toName)`
		 * order.
		 *
		 * @throws IllegalArgumentException when a reached name is no station track, or a track name repeats
		 */
		fun of(
			trainLengthMetres: Double,
			stationTracks: List<StationTrackLength>,
			reach: Map<RoutePair, Collection<String>>
		): ThroughRouteCapacity {
			val byName = stationTracks.associateBy { it.name }
			require(byName.size == stationTracks.size) { "Station track names repeat: ${stationTracks.map { it.name }}" }
			val pairs =
				reach.entries
					.sortedWith(compareBy<Map.Entry<RoutePair, Collection<String>>> { it.key.fromName }.thenBy { it.key.toName })
					.associate { (pair, names) ->
						names.forEach { require(it in byName) { "Pair $pair reaches $it, which is no station track" } }
						val reached = stationTracks.filter { it.name in names }
						val usable = reached.filter { it.usableLengthMetres >= trainLengthMetres }
						pair to
							PairCapacity(
								reachableStationTracks = reached.map { it.name },
								passengerStopCapacity = usable.count { it.hasPlatform },
								usableCapacity = usable.size
							)
					}
			return ThroughRouteCapacity(trainLengthMetres, stationTracks.toList(), pairs)
		}
	}
}

/**
 * One station track of a [ThroughRouteCapacity] (Issue #1640).
 *
 * @property name the `Station` platform-track name (`k1`, ...)
 * @property usableLengthMetres the usable length: the station-track block between its two bounding signals
 * @property hasPlatform `false` for a station track without a platform edge (Praha `k9`; the no-platform set of the
 *   `TrainPlan` of #1644)
 */
data class StationTrackLength(
	val name: String,
	val usableLengthMetres: Double,
	val hasPlatform: Boolean
)

/**
 * The capacity of one through route (Issue #1640).
 *
 * @property reachableStationTracks the station tracks that lie on a switch-legal route of the pair, in `Station`
 *   order, whatever their length; empty when the pair has no legal route
 * @property passengerStopCapacity the reachable tracks usable for the train that have a platform
 * @property usableCapacity all reachable tracks usable for the train
 */
data class PairCapacity(
	val reachableStationTracks: List<String>,
	val passengerStopCapacity: Int,
	val usableCapacity: Int
)
