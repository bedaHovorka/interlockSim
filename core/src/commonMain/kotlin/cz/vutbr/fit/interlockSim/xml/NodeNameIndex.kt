/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.xml

import cz.vutbr.fit.interlockSim.context.RailwayNetGrid
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.util.Point

/**
 * The one generated-name uniqueness check over ALL NodeCells of a grid -- switches, semaphores and
 * InOuts alike (Issue #1534, Goal 9B).
 *
 * A name generated from a grid position (a switch's [GeneratedElementName.switchAt], a semaphore's
 * [GeneratedSemaphoreName.at]) must not be the explicit name of any other NodeCell: a dispatcher
 * could not tell the two apart. Two callers share it:
 *
 * - [XmlContextReader] at load, with the names it generated for unnamed elements
 *   ([requireGeneratedNamesUnique], fix hint [XML_FIX]);
 * - `DefaultSimulationContext.fromEditingContext` for every context, so one built in code rejects
 *   what the XML load rejects ([requireCodeBuiltNamesUnique]): a blank switch is addressed by the
 *   generated form of its position ([GeneratedElementName.switchName]), fix hint [CODE_FIX].
 *
 * Both return the stable name→position map of the grid, the basis of a single name index over
 * InOuts, semaphores and switches.
 */
internal object NodeNameIndex {
	/** The fix the XML load's rejection names: the element gets a name in the file. */
	const val XML_FIX = "a name attribute in the XML"

	/** The fix the rejection of a context built in code names. */
	const val CODE_FIX = "an explicit name in code or move it to another position"

	/**
	 * Fails a context built in code whose blank switch's generated name is the explicit name of
	 * another NodeCell; returns the stable name→position map ([requireGeneratedNamesUnique]).
	 * A switch explicitly named its OWN position form is no clash: it is not blank.
	 */
	fun requireCodeBuiltNamesUnique(grid: RailwayNetGrid<*>): Map<String, Point> =
		requireGeneratedNamesUnique(grid, blankSwitchNames(grid), CODE_FIX)

	/**
	 * Fails with an [IllegalArgumentException] naming both positions and [fix] when a name of
	 * [generatedNames] (position → generated name) is also the name of a NodeCell at another
	 * position. On success returns every non-blank stable name of the grid -- the cell's own name,
	 * else its generated one -- mapped to its position, in the `x`-outer `getCellAt` scan order of
	 * the network ports; a name held by two cells (plain duplicate explicit names) keeps the cell
	 * scanned last, their last-wins order.
	 */
	fun requireGeneratedNamesUnique(
		grid: RailwayNetGrid<*>,
		generatedNames: Map<Point, String>,
		fix: String
	): Map<String, Point> {
		val positionByGeneratedName = generatedNames.entries.associate { (position, name) -> name to position }
		val positionByName = LinkedHashMap<String, Point>()
		for (x in 0 until grid.cols) {
			for (y in 0 until grid.rows) {
				val position = Point(x, y)
				val name = generatedNames[position] ?: nameOf(grid.getCellAt(x, y)) ?: continue
				if (name.isBlank()) continue
				if (position !in generatedNames) {
					positionByGeneratedName[name]?.let { throw clash(grid, it, name, position, fix) }
				}
				positionByName[name] = position
			}
		}
		return positionByName
	}

	/** The generated name of every blank switch, the fallback a consumer addresses it by. */
	private fun blankSwitchNames(grid: RailwayNetGrid<*>): Map<Point, String> {
		val result = LinkedHashMap<Point, String>()
		for (x in 0 until grid.cols) {
			for (y in 0 until grid.rows) {
				val cell = grid.getCellAt(x, y)
				if (isSwitch(cell) && nameOf(cell).isNullOrBlank()) {
					result[Point(x, y)] = GeneratedElementName.switchAt(Point(x, y))
				}
			}
		}
		return result
	}

	/** The name of a static or dynamic NodeCell; `null` for any other cell (track parts). */
	private fun nameOf(cell: Cell?): String? =
		when (cell) {
			is NodeCell -> cell.getName()
			is DynamicRailSwitch -> cell.name
			is DynamicRailSemaphore -> cell.name
			is DynamicInOut -> cell.name
			else -> null
		}

	private fun isSwitch(cell: Cell?): Boolean = cell is RailSwitch || cell is DynamicRailSwitch

	private fun clash(
		grid: RailwayNetGrid<*>,
		generatedAt: Point,
		name: String,
		holderAt: Point,
		fix: String
	): IllegalArgumentException {
		val element = if (isSwitch(grid[generatedAt])) "RailSwitch" else "RailSemaphore"
		return IllegalArgumentException(
			"The unnamed $element at ${format(generatedAt)} gets the generated name $name, " +
				"which is already the name of the element at ${format(holderAt)}; " +
				"give the $element at ${format(generatedAt)} $fix"
		)
	}

	private fun format(position: Point): String = "(${position.x},${position.y})"
}
