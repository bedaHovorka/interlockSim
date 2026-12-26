/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.util

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock

/**
 * The unique grid id of every graph block of [environment] (`BlockOccupancyReading.sectionId`, Issue #1473;
 * the route-table section names, Issue #1471): each block's two end points in row order,
 * `(x1,y1)-(x2,y2)`, the form `Station` computes for `Station.StationBlock.id`. The graph keys a
 * block by its end-point pair, so two blocks cannot share both ends today; should they, the later
 * ones in row order of their first end point get `/2`, `/3`, ... so the id stays unique.
 *
 * The graph's end points never change within a context, so a caller may build the map once.
 */
internal fun sectionIdsOf(environment: SimulationEnvironment): Map<DynamicTrackBlock, String> {
	val graph = environment.getGraph()
	val endpoints: Map<DynamicTrackBlock, List<Point>> =
		graph
			.nodeSet()
			.sortedWith(Array2DMap.POINT_COMPARATOR)
			.flatMap { node -> graph[node].map { it to node } }
			.groupBy(keySelector = { it.first }, valueTransform = { it.second })
	val seen = mutableMapOf<String, Int>()
	return endpoints.mapValues { (_, ends) ->
		val base = ends.joinToString("-") { "(${it.x},${it.y})" }
		val count = (seen[base] ?: 0) + 1
		seen[base] = count
		if (count == 1) base else "$base/$count"
	}
}
