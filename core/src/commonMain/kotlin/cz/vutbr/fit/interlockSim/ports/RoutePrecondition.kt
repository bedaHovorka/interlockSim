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

import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch

/**
 * What a route command planned on snapshot [snapshotTick] needs at commit (Issue #1465, SP3.10): the
 * conditions the kernel re-checks against live state at the drain, not a record of what the snapshot
 * showed. Plain values only, so the routing thread can build it off the simulation thread.
 *
 * @property snapshotTick the tick N of the snapshot the command was planned on; tick 0 is the empty
 *   snapshot, so it must be positive
 * @property routeKey the route id the planner chose; `null` for a through route
 * @property fromName the route origin's name (`RouteTableEntry.fromName`, Issue #1471)
 * @property sectionIds the route's track sections in travel order, by sectionId
 *   (`BlockOccupancyReading.sectionId`); never empty
 * @property switchSettings the switch positions the route needs, in travel order
 * @since Issue #1465
 */
data class RoutePrecondition(
	val snapshotTick: Long,
	val routeKey: String?,
	val fromName: String,
	val sectionIds: List<String>,
	val switchSettings: List<SwitchSetting>
) {
	init {
		require(snapshotTick > 0) { "snapshotTick must be positive (tick 0 is the empty snapshot), was $snapshotTick" }
		require(sectionIds.isNotEmpty()) { "A route precondition names at least one section" }
	}
}

/**
 * One switch position a planned route needs (Issue #1465; shared with the route table of Issue #1471).
 *
 * @property switchName the switch's stable name, as the port's switch index keys it (`switchesByStableName`),
 *   the key of `SwitchReading.name`
 * @property conf the position the route needs
 */
data class SwitchSetting(
	val switchName: String,
	val conf: RailSwitch.Conf
)

/**
 * A [RoutePrecondition] together with the drain tick D at which it is re-checked (Issue #1465). D
 * travels with N in one value, so "a drain without a snapshot" cannot be expressed.
 *
 * @property precondition what the command was planned on
 * @property drainTick the tick D of the control-step drain that carries the command out; never before N
 * @property replacesRouteId the route a `reroute` released just before this request, in the same drain
 *   (`LowLevelCommand.SetRoute.afterReleaseOf`, Issue #1639), or `null`. When set, every planned section must
 *   be free: a section still held by the train itself is a section of the released route that the approach
 *   lock keeps (*přibližovací závěr*), and the replacement is refused at D with that section as the conflict
 *   (traffic-simulation-expert ruling, round 2, 2026-12-12).
 */
data class RouteRecheck(
	val precondition: RoutePrecondition,
	val drainTick: Long,
	val replacesRouteId: String? = null
) {
	init {
		require(drainTick >= precondition.snapshotTick) {
			"drainTick $drainTick is before the snapshot tick ${precondition.snapshotTick}"
		}
	}
}
