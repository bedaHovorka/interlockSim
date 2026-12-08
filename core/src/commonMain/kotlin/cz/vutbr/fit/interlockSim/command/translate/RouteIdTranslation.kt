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
 * A produced emergency cancel is refused `DROPPED_INVALID` until the emergency channel exists (#1484):
 * nothing carries an `EmergencyCancel` today, so carrying it out (or keeping the command in the cycle
 * without a commit) would be silent loss. #1484 turns the refusal back into an emergency command.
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
		if (command.emergency) {
			return refused(
				DenialCode.DROPPED_INVALID,
				"The emergency cancel of route ${route.routeId} is dropped: the emergency channel is not wired yet (#1484)"
			)
		}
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
		return Outcome.Commands(listOf(LowLevelCommand.RenewRoute(route.routeId, author, parentSeq)))
	}

	private fun noRoute(routeId: String): Outcome =
		refused(DenialCode.NO_ROUTE_HELD, "No live route has the id '$routeId'")
}
