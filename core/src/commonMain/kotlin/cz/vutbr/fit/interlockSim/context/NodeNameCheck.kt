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

import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.util.Point
import cz.vutbr.fit.interlockSim.xml.GeneratedElementName

/**
 * The one generated-name uniqueness check over ALL NodeCells of an editing grid -- switches,
 * semaphores and InOuts alike (Issue #1534, Goal 9B).
 *
 * A name generated from a grid position (a switch's [GeneratedElementName.switchAt], a semaphore's
 * `GeneratedSemaphoreName.at`) must not be the explicit name of any other NodeCell: a dispatcher
 * could not tell the two apart. Two callers share it, and both pass the static editing grid:
 *
 * - `XmlContextReader` at load, with the names it generated for unnamed elements
 *   ([requireGeneratedNamesUnique], fix hint [XML_FIX]);
 * - [DefaultSimulationContext.fromEditingContext] for every context, so one built in code rejects
 *   what the XML load rejects ([requireCodeBuiltNamesUnique]): a blank switch is addressed by the
 *   generated form of its position ([GeneratedElementName.switchName]), fix hint [CODE_FIX].
 */
internal object NodeNameCheck {
	/** The fix the XML load's rejection names: the element gets a name in the file. */
	const val XML_FIX = "a name attribute in the XML"

	/** The fix the rejection of a context built in code names. */
	const val CODE_FIX = "an explicit name in code or move it to another position"

	/**
	 * Fails a context built in code whose blank switch's generated name is the explicit name of
	 * another NodeCell of the editing [grid] ([requireGeneratedNamesUnique]). A switch explicitly
	 * named its OWN position form is no clash: it is not blank. A blank semaphore gets no fallback
	 * name in a code-built context, so it takes no part.
	 */
	fun requireCodeBuiltNamesUnique(grid: RailwayNetGrid<*>) {
		requireGeneratedNamesUnique(grid, blankSwitchNames(grid), CODE_FIX)
	}

	/**
	 * Fails with an [IllegalArgumentException] naming both positions and [fix] when a name of
	 * [generatedNames] (position → generated name) is also the name of a NodeCell of the editing
	 * [grid] at another position. Whether any clash is reported does not depend on the scan
	 * order; when several exist, the x-outer scan names the first.
	 */
	fun requireGeneratedNamesUnique(
		grid: RailwayNetGrid<*>,
		generatedNames: Map<Point, String>,
		fix: String
	) {
		if (generatedNames.isEmpty()) return
		val positionByGeneratedName = generatedNames.entries.associate { (position, name) -> name to position }
		for (x in 0 until grid.cols) {
			for (y in 0 until grid.rows) {
				val position = Point(x, y)
				if (position in generatedNames) continue
				val name = (grid.getCellAt(x, y) as? NodeCell)?.getName() ?: continue
				positionByGeneratedName[name]?.let { throw clash(grid, it, name, position, fix) }
			}
		}
	}

	/** The generated name of every blank switch, the fallback a consumer addresses it by. */
	private fun blankSwitchNames(grid: RailwayNetGrid<*>): Map<Point, String> {
		val result = LinkedHashMap<Point, String>()
		for (x in 0 until grid.cols) {
			for (y in 0 until grid.rows) {
				val cell = grid.getCellAt(x, y)
				if (cell is RailSwitch && cell.getName().isBlank()) {
					result[Point(x, y)] = GeneratedElementName.switchAt(Point(x, y))
				}
			}
		}
		return result
	}

	private fun clash(
		grid: RailwayNetGrid<*>,
		generatedAt: Point,
		name: String,
		holderAt: Point,
		fix: String
	): IllegalArgumentException {
		val element = if (grid[generatedAt] is RailSwitch) "RailSwitch" else "RailSemaphore"
		return IllegalArgumentException(
			"The unnamed $element at ${format(generatedAt)} gets the generated name $name, " +
				"which is already the name of the element at ${format(holderAt)}; " +
				"give the $element at ${format(generatedAt)} $fix"
		)
	}

	private fun format(position: Point): String = "(${position.x},${position.y})"
}
