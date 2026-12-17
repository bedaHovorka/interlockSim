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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * The translations of the two commands that name a route by its id, `R<n>` (ADR part 2 §2.2, §2.3):
 * `cancel_route(route, emergency?)` and `renew_route(route)`. The id must be live in the snapshot. The
 * chain a cancel frees is worked out at commit, from the live per-route sets (ADR part 2 §2.4), not here.
 *
 * With `emergency` the cancel becomes an `EmergencyCancel` for the emergency channel (Issue #1484, ADR part 2 §2.6),
 * outside the routing batch: an entered route is accepted (its STOP half is carried out at D; the release half is
 * refused there).
 *
 * A renewal (Issue #1589; traffic-simulation-expert ruling 2026-12-12, option B) checks the id first
 * (`NO_ROUTE_HELD`), then its owner: active (approved, started or not) or queued. Any other owner is refused
 * `TRAIN_ALREADY_EXITED`: the snapshot cannot tell an exited owner from a phantom one, and every route producer
 * checks its owner at set time (#1459 O2), so `UNKNOWN_TRAIN` is unreachable here. An owner that exits between N
 * and D gets this renewal once (the safety net waits at most one TTL more); its next renewal is refused at N.
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
internal object RouteIdTranslation {
	fun cancel(
		view: PlanningView,
		command: HighLevelCommand.CancelRoute,
		author: ActionAuthor?,
		parentSeq: Long
	): Outcome {
		val route = view.route(command.routeId) ?: return noRoute(command.routeId)
		if (command.emergency) return Outcome.Emergency(LowLevelCommand.EmergencyCancel(route.routeId, author, parentSeq))
		if (route.entered && view.isActive(route.trainId)) {
			return Outcome.Refused(
				Denial.Plain(
					DenialCode.TRAIN_ON_RESERVED_BLOCK,
					"Route ${route.routeId} is entered by train '${route.trainId}'; it is released by the train itself",
					conflictAt = ConflictElement(ConflictKind.ROUTE, route.routeId, holder = route.trainId)
				)
			)
		}
		return Outcome.Commands(listOf(LowLevelCommand.ReleaseRoute(route.routeId, author, parentSeq)))
	}

	fun renew(
		view: PlanningView,
		command: HighLevelCommand.RenewRoute,
		author: ActionAuthor?,
		parentSeq: Long
	): Outcome {
		val route = view.route(command.routeId) ?: return noRoute(command.routeId)
		if (!view.isKnown(route.trainId)) {
			return refused(DenialCode.TRAIN_ALREADY_EXITED, "Train '${route.trainId}' is no longer in the run")
		}
		return Outcome.Commands(listOf(LowLevelCommand.RenewRoute(route.routeId, author, parentSeq)))
	}

	private fun noRoute(routeId: String): Outcome =
		refused(DenialCode.NO_ROUTE_HELD, "No live route has the id '$routeId'")
}
