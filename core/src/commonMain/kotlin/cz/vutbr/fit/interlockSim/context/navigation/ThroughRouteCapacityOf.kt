/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.exceptions.RouteSearchBudgetExceededException
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.StationTrackLength
import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.sim.SwitchLegalPairs

/**
 * Build the [ThroughRouteCapacity] of [environment] for a train of [trainLengthMetres] (Issue #1640; ruling of the
 * traffic-simulation-expert, fork A): one builder for every arm, never derived from an arm's route table.
 *
 * For every ordered InOut pair with `from !== to`: when [SwitchLegalPairs.accepts] admits it (the pair source
 * `PrahaGeneratedPairsTest` pins), the station tracks that lie on any route `RouteFinder.findRoutes` returns for it
 * (every `Station.platformTracks` block a route crosses); otherwise none. The usable length of each station track is
 * [Station.StationBlock.usableLengthMetres]; [noPlatformStationTracks] are usable but no passenger stop.
 *
 * Call it at wiring, on the thread that builds the context, before `run()`; never in a kDisco process or a control
 * step. The searches warm the navigator's route cache, a pure memo over static topology that changes no answer.
 */
fun throughRouteCapacityOf(
	environment: SimulationEnvironment,
	trainLengthMetres: Double,
	noPlatformStationTracks: Set<String>
): ThroughRouteCapacity {
	val platformTracks = Station.from(environment).platformTracks
	val stationTracks =
		platformTracks.map { StationTrackLength(it.name, it.usableLengthMetres, it.name !in noPlatformStationTracks) }
	val navigator = environment.getRoutingServices().getTopologyNavigator()
	val legal = SwitchLegalPairs(environment)
	val finder = environment.getRouteFinder()
	val inOuts = environment.getInOuts().toList()
	val reach =
		inOuts
			.flatMap { from -> inOuts.filter { it !== from }.map { from to it } }
			.associate { (from, to) ->
				val reached =
					if (legal.accepts(from, to)) {
						// Fail fast on an over-budget pair (issue #1640 review round; issue #1466 owner ruling O8): the
						// finder would otherwise answer the empty list of an inconclusive search and the pair would be
						// published as a definite 0/0. The probe warms the same cache entry the finder reads.
						when (val search = navigator.routeSearch(from.staticRef, to.staticRef, DEFAULT_MAX_PATH_DEPTH)) {
							is RouteSearch.Completed -> {
								// The probe only had to finish within its budget.
							}

							is RouteSearch.BudgetExceeded -> {
								throw RouteSearchBudgetExceededException(
									start = from.name,
									target = to.name,
									nodeBudget = search.nodeBudget,
									expandedNodes = search.expandedNodes
								)
							}
						}
						val routes = finder.findRoutes(from.staticRef, to.staticRef, environment, maxRoutes = Int.MAX_VALUE)
						platformTracks
							.filter { track ->
								routes.any { route -> route.segments.any { it === track.block || it === track.block.staticRef } }
							}.map { it.name }
					} else {
						emptyList()
					}
				RoutePair(from.name, to.name) to reached
			}
	return ThroughRouteCapacity.of(trainLengthMetres, stationTracks, reach)
}
