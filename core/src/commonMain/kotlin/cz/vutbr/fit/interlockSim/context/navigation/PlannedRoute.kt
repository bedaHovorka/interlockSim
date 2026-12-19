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

import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection

/**
 * A route request planned on snapshot [snapshotTick] and carried out at drain [drainTick], resolved to the
 * live elements it names (Issue #1465, SP3.10). The only kernel entry that takes one is
 * [PathReservationService.reservePlannedPath]. The ticks are opaque values copied into a refusal; the
 * kernel reads no tick source.
 *
 * @property snapshotTick N, the tick of the snapshot the request was planned on
 * @property drainTick D, the tick of the drain that carries it out
 * @property routeKey the planner's route id; `null` for a through route
 * @property fromName the route origin's name, as the planner sent it
 * @property sections one entry per sent sectionId, in travel order (repeats allowed)
 * @property switches the switch positions the route needs, in travel order
 * @property sectionsMustBeFree whether every planned section must be FREE, not merely free or the train's own: the
 *   replacement of a `reroute`, whose released route may still hold sections in the approach lock (Issue #1639)
 * @property replacesRouteId the kernel id of the route this request replaces in a `reroute`; a granted plan with it
 *   is noted as that route's replacement in the pending deferred cancels (reroute exemption, Issue #1664). `null`
 *   for every other request
 * @since Issue #1465
 */
data class PlannedRoute(
	val snapshotTick: Long,
	val drainTick: Long,
	val routeKey: String?,
	val fromName: String,
	val sections: List<PlannedSection>,
	val switches: List<PlannedSwitch>,
	val sectionsMustBeFree: Boolean = false,
	val replacesRouteId: Long? = null
) {
	/** Whether the candidate [path] runs over exactly the planned sections, position by position. */
	fun matches(path: List<TrackSection>): Boolean =
		path.size == sections.size && path.indices.all { path[it].getTrackBlock() === sections[it].block }
}

/**
 * One planned section: the sectionId as sent and the block it names.
 *
 * @property sectionId the id as the planner sent it
 * @property block the live block
 */
data class PlannedSection(
	val sectionId: String,
	val block: DynamicTrackBlock
)

/**
 * One planned switch position: the switch name as sent, the live switch and the position the route needs.
 *
 * @property switchName the name as the planner sent it
 * @property switch the live switch
 * @property conf the position the route needs
 */
data class PlannedSwitch(
	val switchName: String,
	val switch: DynamicRailSwitch,
	val conf: RailSwitch.Conf
)

/**
 * Which precondition of a [PlannedRoute] no longer holds at the drain (Issue #1465). Checked in this
 * order; the first unmet one refuses.
 */
enum class PreconditionChangeKind {
	/** The route origin is no longer contiguous with the train's footprint. */
	ORIGIN,

	/** A planned section is held by another train. */
	SECTION,

	/** A planned switch is claimed by another train, or locked in another position. */
	SWITCH,

	/** The planned section sequence is not a route from the origin to the target. */
	ROUTE
}

/**
 * The changed element of a [PathReservationService.ReservationResult.PreconditionChanged] (Issue #1465).
 *
 * @property kind which precondition failed
 * @property name the origin name, the sectionId or the switch name as sent, or the routeKey (`null` for a
 *   through route)
 * @property holder the train that holds the section or claims the switch, when one does
 * @property held the switch's current position, for [PreconditionChangeKind.SWITCH]
 * @property required the position the route needs, for [PreconditionChangeKind.SWITCH]
 */
data class PreconditionChange(
	val kind: PreconditionChangeKind,
	val name: String?,
	val holder: String? = null,
	val held: RailSwitch.Conf? = null,
	val required: RailSwitch.Conf? = null
)
