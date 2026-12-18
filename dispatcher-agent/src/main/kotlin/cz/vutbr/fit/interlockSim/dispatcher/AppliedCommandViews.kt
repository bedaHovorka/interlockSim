/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionSubject
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionKind

/**
 * The [ActionSubject.command] of a renewal (`renew_route`, Issue #1589), which `IdleWorkWatchdogStep.commandSink`
 * does not note into the idle clock.
 */
internal const val RENEW_ROUTE_COMMAND: String = "renew_route"

/**
 * How [DispatchDecisionApplier] names a [HighLevelCommand] it carries out in the run record: the decision
 * kind (the simple name of the `DispatchDecision` it stands for, as `AuthoredAction.decisionKind` has
 * always recorded) and the [ActionSubject]. A command that arrives as a decision and one that a CI twin
 * hands in directly are recorded alike (Issue #1480). `null` for a `no_op`, which is never an action.
 *
 * Only the commands the agent stack carries out today have a name of their own; a V2 command is recorded
 * under its own simple name and the train it names (SP11 gives the V2 tools their record rows). Its subject spells
 * the call's arguments as `RejectionRecordingTool` does for a pre-check refusal of the same call: `via` as `from`,
 * the target as `to`, and the route id of `cancel_route` and `renew_route` (which name no train) as `to`, so the
 * refusals of two different routes never chain as one in `RepeatCounter`.
 */
internal fun HighLevelCommand.recordedAs(): Pair<String, ActionSubject>? =
	when (this) {
		is HighLevelCommand.NoOp -> null
		is HighLevelCommand.ApproveTrain ->
			"ApproveTrain" to ActionSubject(DispatchDecisionKind.APPROVE_TRAIN.commandType, train)
		is HighLevelCommand.ReservePath ->
			"ReservePath" to
				ActionSubject(DispatchDecisionKind.RESERVE_PATH.commandType, train, fromSemaphoreName, toTargetName)
		is HighLevelCommand.RequestRoute ->
			"RequestRoute" to ActionSubject(DispatchDecisionKind.REQUEST_ROUTE.commandType, train, fromName, toName)
		is HighLevelCommand.CancelTrainRoutes ->
			"ReleaseRoute" to ActionSubject(DispatchDecisionKind.RELEASE_ROUTE.commandType, train)
		is HighLevelCommand.SetRoute -> "SetRoute" to ActionSubject("set_route", train, via.orEmpty(), target)
		is HighLevelCommand.Reroute -> "Reroute" to ActionSubject("reroute", train, via.orEmpty(), target)
		is HighLevelCommand.CancelRoute -> "CancelRoute" to ActionSubject("cancel_route", "", to = routeId)
		is HighLevelCommand.RenewRoute -> "RenewRoute" to ActionSubject(RENEW_ROUTE_COMMAND, "", to = routeId)
		is HighLevelCommand.HoldTrain -> "HoldTrain" to ActionSubject("hold_train", train)
		is HighLevelCommand.ReleaseHold -> "ReleaseHold" to ActionSubject("release_hold", train)
	}

/**
 * The [AppliedOutcome] the agent reads for a V1 route request (the `RequestRoute` decision, or the
 * `request_route` command a CI twin hands in) that the kernel answered with [result]; one branch per
 * result, each text unchanged from the per-result handlers it replaces (Issues #903, #973, #1066, #1459,
 * #1465). [id] and [tickIndex] are the correlation's.
 */
internal fun requestRouteOutcome(
	command: HighLevelCommand.RequestRoute,
	result: RouteRequestResult,
	id: CommandId,
	tickIndex: Long
): AppliedOutcome {
	val train = command.train
	val from = command.fromName
	val to = command.toName
	return when (result) {
		is RouteRequestResult.Reserved -> AppliedOutcome.Reserved(train, from, to, result.blocksCount, id, tickIndex)
		is RouteRequestResult.AllPathsBlocked -> AppliedOutcome.Blocked(train, from, to, result.attemptedPaths, id, tickIndex)
		is RouteRequestResult.Conflict ->
			AppliedOutcome.Conflicted(train, from, to, result.blockName, result.existingOwner, id, tickIndex)
		// Issue #1464: an over-budget search publishes the outcome of no route (text unchanged).
		is RouteRequestResult.NoRouteExists,
		is RouteRequestResult.RouteSearchInconclusive -> AppliedOutcome.NoRoute(train, from, to, id, tickIndex)
		is RouteRequestResult.UnresolvedEndpoint ->
			AppliedOutcome.UnresolvedEndpoint(train, from, to, result.endpointName, id, tickIndex)
		is RouteRequestResult.OriginNotContiguous ->
			AppliedOutcome.OriginNotContiguous(train, from, to, result.reason, id, tickIndex)
		is RouteRequestResult.GeometricallyImpossible ->
			AppliedOutcome.GeometricallyImpossible(train, from, to, result.reason, id, tickIndex)
		is RouteRequestResult.DivergesFromHeldRoute ->
			AppliedOutcome.DivergesFromHeldRoute(train, from, to, result.heldTarget, result.reason, id, tickIndex)
		// Issue #1459: the command is one the validator should have refused; the message names the train.
		is RouteRequestResult.UnknownTrain ->
			AppliedOutcome.DroppedInvalid(
				commandType = DispatchDecisionKind.REQUEST_ROUTE.commandType,
				trainId = train,
				message = "Unknown train '${result.trainName}': it is neither queued nor active, so no route was set",
				id = id,
				tickIndex = tickIndex
			)
		// Issue #1465: the leaf's init guarantees the typed subtype.
		is RouteRequestResult.PreconditionChanged ->
			AppliedOutcome.PreconditionChanged(
				train,
				from,
				to,
				result.denial as Denial.PreconditionChanged,
				id,
				tickIndex
			)
	}
}
