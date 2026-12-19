/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports.denial

import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch

/**
 * The kind of network element a [ConflictElement] names (#1463 Q1, plus [ROUTE] from the #1464 ruling R2.2).
 *
 * @since Issue #1464
 */
enum class ConflictKind {
	/** A track block; the name is its stable block id (`BlockIdentity.stableBlockId`). */
	BLOCK,

	/** A rail switch; may carry the held and required positions. */
	SWITCH,

	/** A signal. */
	SIGNAL,

	/** The end of the route the train holds. */
	ROUTE_END,

	/** A requested endpoint name. */
	ENDPOINT,

	/** A route, named by the route id the dispatcher sees (#1483). */
	ROUTE,

	/**
	 * A track section of a planned route, named by its sectionId (`BlockOccupancyReading.sectionId`,
	 * Issue #1467), never by the stable block id of [BLOCK] (Issue #1465).
	 */
	SECTION
}

/**
 * One element that stands in the way of a request, by name only: no live domain object.
 *
 * @property kind what the element is
 * @property name its name; for [ConflictKind.BLOCK] the stable block id
 * @property holder the train that holds it, when one is known
 * @property held the position a switch is in, for [ConflictKind.SWITCH]
 * @property required the position the request needs, for [ConflictKind.SWITCH]; `null` when only the
 *   claim conflicts (the switch may already be in the needed position)
 * @since Issue #1464
 */
data class ConflictElement(
	val kind: ConflictKind,
	val name: String?,
	val holder: String? = null,
	val held: RailSwitch.Conf? = null,
	val required: RailSwitch.Conf? = null
)
