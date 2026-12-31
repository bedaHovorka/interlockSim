/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.util.Array2DMap
import cz.vutbr.fit.interlockSim.util.Point

/**
 * A line end from which a train reaches a switch before any signal that faces it (Issue #1956). The train then has no
 * place to stop before the first switch. A warning only: it blocks no edit, no save and no run.
 *
 * @property text the one English text that every place shows
 */
data class EntrySignalFinding(
	val text: String
)

/**
 * The line ends of [context] without an entry signal, in row order. From each InOut the check follows the track inwards
 * to the first switch. A signal that faces the other way does not count; the first one is named. Another InOut, the end
 * of the track, a ring, or an element with two tracks at the end that the walk needs gives no finding. Reads only the
 * graph and the grid, which both kinds of context have.
 */
fun entrySignalFindings(context: Context<*, *>): List<EntrySignalFinding> {
	val walk = InwardWalk(context)
	return context
		.getGraph()
		.nodeSet()
		.sortedWith(Array2DMap.POINT_COMPARATOR)
		.filter { walk.isLineEnd(it) }
		.mapNotNull { walk.findingAt(it) }
}

private class InwardWalk(
	context: Context<*, *>
) {
	private val grid = context.getRailWayNetGrid()

	/** A track at a node: the [segment] it leaves by, and the node and segment where it arrives. */
	private class Track(
		val segment: Cell.Segment,
		val next: Point,
		val arriving: Cell.Segment
	)

	/** Built from the edges, not with `assignedEdges`: that throws for two tracks at one end, which a file can hold. */
	private val tracks: Map<Point, List<Track>> =
		context
			.getGraph()
			.entrySet()
			.mapNotNull { (key, _) ->
				val (first, second) = key.toList()
				val firstSegment = key.getValue(first) ?: return@mapNotNull null
				val secondSegment = key.getValue(second) ?: return@mapNotNull null
				listOf(
					first to Track(firstSegment, second, secondSegment),
					second to Track(secondSegment, first, firstSegment)
				)
			}.flatten()
			.groupBy({ it.first }, { it.second })

	fun isLineEnd(node: Point): Boolean = grid[node].let { it is InOut || it is DynamicInOut }

	fun findingAt(lineEnd: Point): EntrySignalFinding? {
		var turnedSignal: Point? = null
		var track = tracks[lineEnd]?.singleOrNull()
		val seen = mutableSetOf(lineEnd)
		while (track != null) {
			val next = track.next
			val arriving = track.arriving
			if (!seen.add(next)) return null
			val cell = grid[next]
			if (cell is RailSwitch || cell is DynamicRailSwitch) return finding(lineEnd, next, turnedSignal)
			if (cell !is RailSemaphore && cell !is DynamicRailSemaphore) return null
			// A signal faces the train that arrives from the other side of its direction() segment; a train arriving
			// through direction() itself leaves the signal (the rule of `Station`).
			if (cell.direction() != arriving) return null
			turnedSignal = turnedSignal ?: next
			track = tracks[next]?.singleOrNull { it.segment != arriving }
		}
		return null
	}

	private fun finding(
		lineEnd: Point,
		switch: Point,
		turnedSignal: Point?
	): EntrySignalFinding {
		val signal =
			turnedSignal
				?.let { " ${label(it, "Signal", "The signal")} faces the other way." }
				.orEmpty()
		return EntrySignalFinding(
			"${label(lineEnd, "Line end", "Line end")} has no entry signal before " +
				"${label(switch, "switch", "the switch")}.$signal"
		)
	}

	/** The element at [node] by its name, or by its position when it has none. */
	private fun label(
		node: Point,
		named: String,
		unnamed: String
	): String {
		val name =
			when (val cell = grid[node]) {
				is NodeCell -> cell.getName()
				is DynamicInOut -> cell.name
				is DynamicRailSemaphore -> cell.name
				is DynamicRailSwitch -> cell.name
				else -> ""
			}
		return if (name.isBlank()) "$unnamed at (${node.x},${node.y})" else "$named $name"
	}
}
