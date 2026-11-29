/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.pathfinding

import cz.vutbr.fit.interlockSim.context.NetworkState
import cz.vutbr.fit.interlockSim.context.RouteFinder
import cz.vutbr.fit.interlockSim.context.navigation.DEFAULT_MAX_PATH_DEPTH
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.paths.Route
import cz.vutbr.fit.interlockSim.objects.paths.SegmentCost
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection

/**
 * Default [RouteFinder] implementation.
 *
 * Lists the routes with the navigator's bounded, cached switch-constrained search
 * ([TopologyNavigator.findAllSwitchConstrainedPaths], depth [DEFAULT_MAX_PATH_DEPTH]; 1B-SP4 D2,
 * Issue #1462), costs each by [directionalCost], sorts them stably by `(cost, element count)`, keeps
 * the `maxRoutes` cheapest and maps them to the domain [Route] with a per-segment [SegmentCost]
 * breakdown. The order is the one [AutomaticPathFindingService.findAllPaths] gives, which this class
 * used before the fold.
 *
 * The [navigator] is the one of the finder's own context scope: static topology only, so the editor's
 * Path Preview never touches dynamic state. The finder must not be called from the routing thread;
 * the off-thread form is the SP4.5 route table.
 */
class DefaultRouteFinder(
	private val navigator: TopologyNavigator
) : RouteFinder {
	override fun findRoutes(
		from: InOut,
		to: InOut,
		state: NetworkState,
		maxRoutes: Int,
		costFunction: PathCostFunction
	): List<Route> {
		val ranked =
			navigator
				.findAllSwitchConstrainedPaths(from, to, DEFAULT_MAX_PATH_DEPTH)
				.map { sections -> RankedRoute(sections, directionalCost(sections, from, costFunction)) }
				.sortedWith(compareBy({ it.cost }, { it.sections.size }))
		val kept = if (ranked.size <= maxRoutes) ranked else ranked.take(maxRoutes)
		return kept.map { route ->
			Route(
				start = from,
				target = to,
				segments = route.sections,
				cost = route.cost,
				costBreakdown = buildBreakdown(route.sections, from, costFunction)
			)
		}
	}

	private class RankedRoute(
		val sections: List<TrackSection>,
		val cost: Double
	)

	/**
	 * Compute per-segment cost contributions by walking the sections in order.
	 */
	private fun buildBreakdown(
		sections: List<TrackSection>,
		start: PathSeparator,
		costFunction: PathCostFunction
	): List<SegmentCost> {
		val breakdown = mutableListOf<SegmentCost>()
		var currentSeparator: PathSeparator = start
		for (section in sections) {
			breakdown.add(SegmentCost(section, costFunction.cost(section, currentSeparator)))
			currentSeparator = section.getSecondEnd(currentSeparator)
		}
		return breakdown
	}
}
