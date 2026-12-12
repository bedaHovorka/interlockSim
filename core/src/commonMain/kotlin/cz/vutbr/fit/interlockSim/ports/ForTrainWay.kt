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

import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission

/*
 * The way of a train ahead of it, read from a dispatch-loop snapshot and the #1471 route table only, and the
 * far-side rule of `hold_train` built on it (command-model ADR part 2 §2.5). The translator (at O and N, through
 * its `PlanningView`) and the train-lifecycle port (at D) share these readings, so they live here, in `ports`,
 * and `ports` does not import the translator package (#1579).
 */

/** The number of a route id `R<n>`, for ordering; ids that are not of that form sort last. */
internal fun routeNumber(routeId: String): Long = routeId.removePrefix("R").toLongOrNull() ?: Long.MAX_VALUE

/** The live routes of [train] in [snapshot], in route-id order. */
internal fun liveRoutesOf(
	snapshot: DispatchLoopSnapshot,
	train: String
): List<RouteReading> =
	snapshot.snapshot.routes
		.filter { it.trainId == train }
		.sortedBy { routeNumber(it.routeId) }

/** The InOut names of the network: the ends of the through pairs of [routeTable], in table order. */
internal fun inOutNamesOf(routeTable: RouteTable): Set<String> =
	routeTable.throughRoutes.keys
		.flatMap { listOf(it.fromName, it.toName) }
		.toCollection(LinkedHashSet())

/**
 * Where the next route of [train] may start: the admission rule's legal origins
 * ([RouteRequestAdmission.legalOriginsOf], sorted), or, for a train that rule leaves open (a moving
 * train), the end of its newest live route. Empty when neither applies.
 */
internal fun originsOf(
	snapshot: DispatchLoopSnapshot,
	routeTable: RouteTable,
	train: String
): List<String> {
	val queued = snapshot.queuedTrains.firstOrNull { it.trainId == train }
	val legal = RouteRequestAdmission.legalOriginsOf(snapshot.snapshot, train, queued, inOutNamesOf(routeTable))
	if (legal != null) return legal.names.sorted()
	return listOfNotNull(liveRoutesOf(snapshot, train).lastOrNull()?.toName)
}

/** The exit InOut of [train]: its timetable destination, active or queued; `null` when [snapshot] has none. */
internal fun exitOf(
	snapshot: DispatchLoopSnapshot,
	train: String
): String? =
	snapshot.snapshot.trainPerception(train)?.destinationInOutName
		?: snapshot.queuedTrains.firstOrNull { it.trainId == train }?.destinationInOutName

/** Every elementary route of [routeTable], in table order. */
internal fun elementaryEntriesOf(routeTable: RouteTable): List<RouteTableEntry> =
	routeTable.routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }

/** Whether [entry] ends at, starts at, crosses or switches at [name]. */
internal fun passes(
	entry: RouteTableEntry,
	name: String
): Boolean =
	entry.toName == name ||
		entry.fromName == name ||
		entry.stationTrackName == name ||
		name in entry.signalNames ||
		entry.switchSettings.any { it.switchName == name }

/**
 * Whether the train X of a give-way [release] will still pass its point P, read on [snapshot] and [routeTable]:
 * the far-side rule of ADR part 2 §2.5. The translator asks it at O and N, the train-lifecycle port at D.
 */
internal fun forTrainWillPass(
	snapshot: DispatchLoopSnapshot,
	routeTable: RouteTable,
	release: HoldRelease.AfterTrainClears
): Boolean = clearOfAhead(snapshot, routeTable, release.trainId, release.clearOfName)

/**
 * Whether [point] lies ahead of [forTrain] (ADR part 2 §2.5): on one of its live routes that it has not passed
 * (the end of any route, a point between two blocks the route still holds, the start of a route it has not
 * entered), at one of its next origins, or on some route-table chain from such an origin to its exit. A point
 * behind the train's tail is on none of them.
 *
 * A route holds its blocks from X's rearmost block on it, so its inner points ([RouteReading.innerPointNames]:
 * an intermediate switch or a signal of either facing) are still ahead of X's tail. The start of an entered
 * route that X straddles is ahead too: X's tail then still holds a block of the route before, whose end it is.
 */
internal fun clearOfAhead(
	snapshot: DispatchLoopSnapshot,
	routeTable: RouteTable,
	forTrain: String,
	point: String
): Boolean {
	val routes = liveRoutesOf(snapshot, forTrain)
	if (routes.any { it.toName == point || point in it.innerPointNames || (!it.entered && it.fromName == point) }) {
		return true
	}
	val origins = originsOf(snapshot, routeTable, forTrain)
	if (point in origins) return true
	val exit = exitOf(snapshot, forTrain) ?: return false
	return reachesExitPassing(elementaryEntriesOf(routeTable), origins, exit, point)
}

/**
 * Whether a chain of [entries] runs from one of [origins] to [exit] and passes [point]: a breadth-first search
 * over the states (node, passed so far). It accepts when (exit, passed) is reachable. Every state is visited
 * once, so the verdict does not depend on the order of the table; a chain may run through a node twice, which is
 * harmless because the hold also ends when the train exits.
 */
private fun reachesExitPassing(
	entries: List<RouteTableEntry>,
	origins: List<String>,
	exit: String,
	point: String
): Boolean {
	val byStart = entries.groupBy { it.fromName }
	val seen = origins.map { it to false }.toMutableSet()
	val frontier = ArrayDeque(seen)
	while (frontier.isNotEmpty()) {
		val (node, passed) = frontier.removeFirst()
		if (node == exit) {
			if (passed) return true
			continue
		}
		for (entry in byStart[node].orEmpty()) {
			val next = entry.toName to (passed || passes(entry, point))
			if (seen.add(next)) frontier.addLast(next)
		}
	}
	return false
}
