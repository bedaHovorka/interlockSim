/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.elementaryEntriesOf
import cz.vutbr.fit.interlockSim.ports.inOutNamesOf
import cz.vutbr.fit.interlockSim.ports.liveRoutesOf
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission
import cz.vutbr.fit.interlockSim.ports.exitOf as exitOfTrain
import cz.vutbr.fit.interlockSim.ports.originsOf as originsOfTrain

/**
 * The facts the translator reads, from the planning snapshot and the route table only (the thread rule of
 * ADR part 1 §1). Every list is built in snapshot order, table order or sorted order, never from a hash
 * set, so a replayed translation gives the same commands (ADR part 1 §6).
 *
 * @property snapshot the planning snapshot N
 * @property routeTable the #1471 route table
 * @since Issue #1480 (Goal 9B SP5.7)
 */
internal class PlanningView(
	val snapshot: DispatchLoopSnapshot,
	val routeTable: RouteTable
) {
	/** The tick N of [snapshot]. */
	val tick: Long get() = snapshot.tick

	/** Whether [train] is approved and perceived in the snapshot. */
	fun isActive(train: String): Boolean = snapshot.snapshot.trainPerception(train) != null

	/** Whether [train] waits in the admission queue. */
	fun isQueued(train: String): Boolean = snapshot.queuedTrains.any { it.trainId == train }

	/**
	 * Whether [train] still awaits its planned departure ([DispatchLoopSnapshot.plannedStopPendingTrains], #1678 chain
	 * ruling): its route chain ends at its first station-track route.
	 */
	fun awaitsPlannedDeparture(train: String): Boolean = train in snapshot.plannedStopPendingTrains

	/** Whether the snapshot knows [train] at all. */
	fun isKnown(train: String): Boolean = isActive(train) || isQueued(train)

	/** The live routes of [train], in route-id order. */
	fun routesOf(train: String): List<RouteReading> = liveRoutesOf(snapshot, train)

	/** The live route with [routeId], or `null`. */
	fun route(routeId: String): RouteReading? = snapshot.snapshot.routes.firstOrNull { it.routeId == routeId }

	/**
	 * Where the next route of [train] may start: the admission rule's legal origins
	 * ([RouteRequestAdmission.legalOriginsOf], sorted), or, for a train that rule leaves open (a moving
	 * train), the end of its newest live route. Empty when neither applies.
	 */
	fun originsOf(train: String): List<String> = originsOfTrain(snapshot, routeTable, train)

	/** The exit InOut of [train]: its timetable destination, active or queued; `null` when the snapshot has none. */
	fun exitOf(train: String): String? = exitOfTrain(snapshot, train)

	/** The InOut names of the network: the ends of the table's through pairs, in table order. */
	private fun inOutNames(): Set<String> = inOutNamesOf(routeTable)

	/** Whether [name] is a station exit or entry (an InOut of the route table). */
	fun isInOut(name: String): Boolean = name in inOutNames()

	/** Whether [name] is the id of a track section some route of the table holds (Issue #1588). */
	fun isSectionId(name: String): Boolean = elementaryEntries().any { name in it.sectionIds }

	/**
	 * Whether the route table knows [name]: an InOut (the through pair keys, tabled even when the pair's
	 * lookup is [RouteLookup.NoRoute] or [RouteLookup.BudgetExceeded]), a signal or InOut an elementary
	 * pair starts or ends at (the pair keys even when that search ran over its budget), or a station track
	 * or switch of a found elementary route. `hold_train`'s `clear_of` names a signal, switch or InOut
	 * (ADR part 2 §2.3), and a target whose search is inconclusive is not an unknown name.
	 */
	fun isKnownName(name: String): Boolean =
		name in inOutNames() ||
			routeTable.routes.keys.any { it.fromName == name || it.toName == name } ||
			elementaryEntries().any {
				it.stationTrackName == name || it.switchSettings.any { setting -> setting.switchName == name }
			}

	/** Every elementary route of the table, in table order. */
	fun elementaryEntries(): List<RouteTableEntry> = elementaryEntriesOf(routeTable)

	/** The elementary routes that start at one of [origins], in table order. */
	fun routesFrom(origins: List<String>): List<RouteTableEntry> = elementaryEntries().filter { it.fromName in origins }

	/** Whether the search of a pair from one of [origins] to [target] ran over its budget. */
	fun searchInconclusive(
		origins: List<String>,
		target: String
	): Boolean = origins.any { routeTable.lookup(it, target) is RouteLookup.BudgetExceeded }
}
