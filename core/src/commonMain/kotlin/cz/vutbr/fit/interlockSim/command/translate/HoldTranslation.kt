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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * The pre-checks of `hold_train(train, for_train, clear_of)` (ADR part 2 §2.3). The hold itself, and when it
 * ends, is the low-level `Hold` on the train-lifecycle port (#1483).
 *
 * The conflict rule (RCE 1a): a held train whose route is already set can lock what the other train needs,
 * a mutual block. So the hold is refused `HOLD_CONFLICTS_WITH_ROUTE` when a live route of `train` shares a
 * section with a live route of `for_train`, or with a route-table route of `for_train`, from where it may
 * start next, that passes `clear_of`. The refusal names that route of `train`; the way out is to cancel it.
 *
 * The far-side rule (owner ruling 2026-11-28, #1483): a hold whose `for_train` X will never pass `clear_of` P is
 * refused `CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN`, at O and at N alike ([forTrainWillPass]). The port refuses the same
 * hold `DROPPED_INVALID` at D, on the snapshot of D.
 *
 * @since Issue #1480 (Goal 9B SP5.7); far-side rule since Issue #1483
 */
internal object HoldTranslation {
	fun refusalOf(
		view: PlanningView,
		command: HighLevelCommand.HoldTrain
	): Denial? {
		val train = command.train
		val forTrain = command.forTrain
		return when {
			train == forTrain ->
				Denial.Plain(DenialCode.BLANK_ARGUMENT, "A train cannot be held for itself ('$train')")
			!view.isActive(train) && view.isQueued(train) ->
				Denial.Plain(DenialCode.TRAIN_NOT_ADMITTED, "Train '$train' is not admitted yet; nothing to hold")
			!view.isActive(train) -> Denial.Plain(DenialCode.UNKNOWN_TRAIN, "Unknown train '$train'")
			!view.isKnown(forTrain) -> Denial.Plain(DenialCode.UNKNOWN_TRAIN, "Unknown train '$forTrain'")
			!view.isKnownName(command.clearOf) ->
				Denial.Plain(DenialCode.UNKNOWN_ENDPOINT, "Unknown point '${command.clearOf}'")
			!clearOfAhead(view, forTrain, command.clearOf) ->
				Denial.Plain(
					DenialCode.CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN,
					"Train '$forTrain' will not pass '${command.clearOf}' on its way to its exit; the hold would never end"
				)
			else -> conflictOf(view, command)
		}
	}

	private fun conflictOf(
		view: PlanningView,
		command: HighLevelCommand.HoldTrain
	): Denial? {
		val otherSections =
			view.routesOf(command.forTrain).flatMap { it.sectionIds } +
				view
					.routesFrom(view.originsOf(command.forTrain))
					.filter { passes(it, command.clearOf) }
					.flatMap { it.sectionIds }
		val conflicting =
			view.routesOf(command.train).firstOrNull { route -> route.sectionIds.any { it in otherSections } }
				?: return null
		return Denial.Plain(
			DenialCode.HOLD_CONFLICTS_WITH_ROUTE,
			"Train '${command.train}' holds route ${conflicting.routeId}, which conflicts with the way of train " +
				"'${command.forTrain}' past ${command.clearOf}; cancel the route first",
			conflictAt = ConflictElement(ConflictKind.ROUTE, conflicting.routeId, holder = command.train),
			alternatives = listOf("cancel_route ${conflicting.routeId}")
		)
	}
}

/**
 * Whether the train X of a give-way [release] will still pass its point P, read on [snapshot] and [routeTable]:
 * the far-side rule of ADR part 2 §2.5. The translator asks it at O and N, the train-lifecycle port at D.
 */
internal fun forTrainWillPass(
	snapshot: DispatchLoopSnapshot,
	routeTable: RouteTable,
	release: HoldRelease.AfterTrainClears
): Boolean = clearOfAhead(PlanningView(snapshot, routeTable), release.trainId, release.clearOfName)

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
	view: PlanningView,
	forTrain: String,
	point: String
): Boolean {
	val routes = view.routesOf(forTrain)
	if (routes.any { it.toName == point || point in it.innerPointNames || (!it.entered && it.fromName == point) }) {
		return true
	}
	val origins = view.originsOf(forTrain)
	if (point in origins) return true
	val exit = view.exitOf(forTrain) ?: return false
	return reachesExitPassing(view.elementaryEntries(), origins, exit, point)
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
