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

/**
 * The [ActionSubject.command] of a renewal (`renew_route`, Issue #1589), which `IdleWorkWatchdogStep.commandSink`
 * does not note into the idle clock.
 */
internal const val RENEW_ROUTE_COMMAND: String = "renew_route"

/**
 * How [DispatchDecisionApplier] names a [HighLevelCommand] it carries out in the run record: the decision
 * kind and the [ActionSubject]. The V1 family keeps the wire names the retired decision type recorded
 * (`AuthoredAction.decisionKind` and the command type the model reads): a by-train release is `ReleaseRoute` /
 * `cancel_route` (Issue #1634: types are renamed, wire names are not). `null` for a `no_op`, which is never an
 * action. A V2 command is recorded under its own simple name and the train it names.
 *
 * A V2 command's subject spells the call's arguments as `RejectionRecordingTool` does for a pre-check refusal of
 * the same call: `via` as `from`, the target as `to`, and the route id of `cancel_route` and `renew_route` (which
 * name no train) as `to`, so the refusals of two different routes never chain as one in `RepeatCounter`.
 */
internal fun HighLevelCommand.recordedAs(): Pair<String, ActionSubject>? =
	when (this) {
		is HighLevelCommand.NoOp -> {
			null
		}

		is HighLevelCommand.ApproveTrain -> {
			"ApproveTrain" to ActionSubject("approve_train", train)
		}

		is HighLevelCommand.ReservePath -> {
			"ReservePath" to
				ActionSubject("reserve_path", train, fromSemaphoreName, toTargetName)
		}

		is HighLevelCommand.RequestRoute -> {
			"RequestRoute" to ActionSubject("request_route", train, fromName, toName)
		}

		is HighLevelCommand.CancelTrainRoutes -> {
			"ReleaseRoute" to ActionSubject("cancel_route", train)
		}

		is HighLevelCommand.SetRoute -> {
			"SetRoute" to ActionSubject("set_route", train, via.orEmpty(), target)
		}

		is HighLevelCommand.Reroute -> {
			"Reroute" to ActionSubject("reroute", train, via.orEmpty(), target)
		}

		is HighLevelCommand.CancelRoute -> {
			"CancelRoute" to ActionSubject("cancel_route", "", to = routeId)
		}

		is HighLevelCommand.RenewRoute -> {
			"RenewRoute" to ActionSubject(RENEW_ROUTE_COMMAND, "", to = routeId)
		}

		is HighLevelCommand.HoldTrain -> {
			"HoldTrain" to ActionSubject("hold_train", train)
		}

		is HighLevelCommand.ReleaseHold -> {
			"ReleaseHold" to ActionSubject("release_hold", train)
		}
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
		is RouteRequestResult.Reserved -> {
			AppliedOutcome.Reserved(train, from, to, result.blocksCount, id, tickIndex)
		}

		is RouteRequestResult.AllPathsBlocked -> {
			AppliedOutcome.Blocked(train, from, to, result.attemptedPaths, id, tickIndex)
		}

		is RouteRequestResult.Conflict -> {
			AppliedOutcome.Conflicted(train, from, to, result.blockName, result.existingOwner, id, tickIndex)
		}

		// Issue #1464: an over-budget search publishes the outcome of no route (text unchanged).
		is RouteRequestResult.NoRouteExists,
		is RouteRequestResult.RouteSearchInconclusive -> {
			AppliedOutcome.NoRoute(train, from, to, id, tickIndex)
		}

		is RouteRequestResult.UnresolvedEndpoint -> {
			AppliedOutcome.UnresolvedEndpoint(train, from, to, result.endpointName, id, tickIndex)
		}

		is RouteRequestResult.OriginNotContiguous -> {
			AppliedOutcome.OriginNotContiguous(train, from, to, result.reason, id, tickIndex)
		}

		is RouteRequestResult.GeometricallyImpossible -> {
			AppliedOutcome.GeometricallyImpossible(train, from, to, result.reason, id, tickIndex)
		}

		is RouteRequestResult.DivergesFromHeldRoute -> {
			AppliedOutcome.DivergesFromHeldRoute(train, from, to, result.heldTarget, result.reason, id, tickIndex)
		}

		// Issue #1459: the command is one the validator should have refused; the message names the train.
		is RouteRequestResult.UnknownTrain -> {
			AppliedOutcome.DroppedInvalid(
				commandType = "request_route",
				trainId = train,
				message = "Unknown train '${result.trainName}': it is neither queued nor active, so no route was set",
				id = id,
				tickIndex = tickIndex
			)
		}

		// Issue #1465: the leaf's init guarantees the typed subtype.
		is RouteRequestResult.PreconditionChanged -> {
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
}

/** The command type of a `no_op`, as the model has always read it (the retired `NoAction`'s wire name). */
internal const val NO_ACTION_COMMAND_TYPE: String = "no_action"

/** The decision kind a `no_op` is named by where one is named at all (the retired `NoAction`'s simple name). */
internal const val NO_ACTION_KIND: String = "NoAction"

/**
 * The command type the model reads for this command, emitted verbatim in [AppliedOutcome.DroppedInvalid.commandType]
 * and its siblings: the tool name of [recordedAs], [NO_ACTION_COMMAND_TYPE] for a `no_op` (Issue #1634; the
 * retired decision kind's `commandType`, value for value).
 */
internal fun HighLevelCommand.commandTypeName(): String = recordedAs()?.second?.command ?: NO_ACTION_COMMAND_TYPE

/** The train this command names, or an empty string when it names none (a `no_op`, a route-id command). */
internal fun HighLevelCommand.extractTrainId(): String = recordedAs()?.second?.trainId.orEmpty()

/** The decision kind an [ActionOutcome] records for this command ([recordedAs]; [NO_ACTION_KIND] for a `no_op`). */
internal fun HighLevelCommand.recordedKind(): String = recordedAs()?.first ?: NO_ACTION_KIND

/** The command, train and endpoints of this command, as an [ActionOutcome] names them (Issue #1464). */
internal fun HighLevelCommand.subject(): ActionSubject =
	recordedAs()?.second ?: ActionSubject(NO_ACTION_COMMAND_TYPE, "")

/**
 * Whether this command belongs to the V1 decision family (the commands the retired decision type mapped to:
 * `approve_train`, the rule-based hop, the V1 route request and by-train release, `no_op`). The applier carries
 * such a command out through its per-command path with today's bookkeeping; a V2 command through the command path.
 * The routed replay feeds only parents of this family (`ReplayCommand`).
 */
fun HighLevelCommand.isDecisionFamily(): Boolean =
	when (this) {
		is HighLevelCommand.ApproveTrain,
		is HighLevelCommand.ReservePath,
		is HighLevelCommand.RequestRoute,
		is HighLevelCommand.CancelTrainRoutes,
		is HighLevelCommand.NoOp -> true

		is HighLevelCommand.SetRoute,
		is HighLevelCommand.Reroute,
		is HighLevelCommand.CancelRoute,
		is HighLevelCommand.RenewRoute,
		is HighLevelCommand.HoldTrain,
		is HighLevelCommand.ReleaseHold -> false
	}
