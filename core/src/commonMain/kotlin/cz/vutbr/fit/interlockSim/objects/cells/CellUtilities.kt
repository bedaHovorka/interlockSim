/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.objects.cells

import cz.vutbr.fit.interlockSim.exceptions.requireValidState
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator

/**
 * Domain-specific utility functions for working with Cell objects.
 *
 * This object contains utilities that depend on domain model classes (NodeCell, SimulationContext).
 * For type-agnostic utilities, see [cz.vutbr.fit.interlockSim.util.Util].
 */
object CellUtilities {
	/**
	 * Most used cast in program - asserts and casts to NodeCell
	 *
	 * In simulation contexts, handles both static NodeCell objects and Dynamic* wrappers
	 * (DynamicInOut, DynamicRailSwitch, DynamicRailSemaphore) by extracting their static NodeCell.
	 *
	 * @param obj object to cast (NodeCell or Dynamic* wrapper)
	 * @return casted NodeCell instance (or extracted static NodeCell from Dynamic wrapper)
	 * @throws IllegalStateException if obj is neither NodeCell nor Dynamic* wrapper
	 */
	fun assertNodeCell(obj: Any): NodeCell {
		// Handle Dynamic* wrappers by extracting their static NodeCell
		when (obj) {
			is DynamicInOut -> {
				return obj.staticRef
			}

			is DynamicRailSwitch -> {
				return obj.staticRef
			}

			is DynamicRailSemaphore -> {
				return obj.staticRef
			}

			is NodeCell -> {
				return obj
			}

			else -> {
				requireValidState(false) {
					"Expected instance of NodeCell or Dynamic* wrapper but got ${obj::class.qualifiedName}: $obj"
				}
				throw IllegalStateException("Unreachable")
			}
		}
	}

	/**
	 * Checks whether two separators refer to the same network element.
	 *
	 * Both are normalised with [assertNodeCell] (a Dynamic* wrapper becomes its static [NodeCell])
	 * and compared by identity, so static/static, dynamic/dynamic and mixed pairs all agree.
	 *
	 * @throws IllegalStateException if either separator is neither a NodeCell nor a Dynamic* wrapper
	 * @since Issue #1123 — replaces the identical private copies in
	 *   [cz.vutbr.fit.interlockSim.context.navigation.DefaultTopologyNavigator] and
	 *   [cz.vutbr.fit.interlockSim.pathfinding.DefaultAutomaticPathFindingService]
	 */
	fun isSameSeparator(
		a: PathSeparator,
		b: PathSeparator
	): Boolean = assertNodeCell(a) === assertNodeCell(b)
}
