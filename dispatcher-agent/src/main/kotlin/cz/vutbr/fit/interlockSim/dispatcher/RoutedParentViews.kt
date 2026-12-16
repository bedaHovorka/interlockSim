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

import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionSubject
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult

/*
 * How the routed drain names a parent in its reports (Issue #1588): a V1 parent by its decision, exactly as before,
 * a V2 parent (no decision) by its command ([recordedAs]).
 */

/** The tool name of this parent's command. */
internal fun RoutedDecision.commandTypeName(): String =
	decision?.commandTypeName() ?: command?.recordedAs()?.second?.command
		?: command?.let { it::class.simpleName }.orEmpty()

/** The train this parent names, or an empty string (a route-id command names none). */
internal fun RoutedDecision.trainIdOf(): String =
	decision?.extractTrainId() ?: command
		?.recordedAs()
		?.second
		?.trainId
		.orEmpty()

/** The decision kind the run record names this parent by. */
internal fun RoutedDecision.recordedKindOf(): String =
	decision?.recordedKind() ?: command?.recordedAs()?.first ?: command?.let { it::class.simpleName } ?: "Unknown"

/** The subject the run record names this parent by. */
internal fun RoutedDecision.subjectOf(): ActionSubject =
	decision?.subject() ?: command?.recordedAs()?.second ?: ActionSubject(commandTypeName(), trainIdOf())

/**
 * The outcome line of a carried-out V2 [command] that came to [result] (Issue #1588): its denial, if any; for a
 * granted `set_route` the id of the route it set, read from [actuator] right after the commit on the simulation
 * thread; for a `cancel_route` whose release was deferred, the deferral (the start signal is at STOP).
 */
internal fun commandOutcomeOf(
	call: String,
	command: HighLevelCommand,
	result: CommitResult,
	actuator: NetworkActuatorPort,
	id: CommandId,
	tickIndex: Long
): AppliedOutcome.CommandOutcome {
	val denial = denialOf(result)
	val routeId =
		if (denial == null &&
			command is HighLevelCommand.SetRoute &&
			result is CommitResult.RouteRequested &&
			result.result is RouteRequestResult.Reserved
		) {
			actuator.newestRouteIdOf(command.train)
		} else {
			null
		}
	val deferred = denial == null && result is CommitResult.RouteReleased && result.release.deferred
	return AppliedOutcome.CommandOutcome(
		call,
		denial == null,
		denial,
		routeId,
		deferred,
		id,
		tickIndex,
		releaseEndOf(result)
	)
}

/**
 * What a route release came to (Issue #1630, the `refused` flag of #1258): refused when the port refused it, deferred
 * when it kept blocks, released otherwise; `null` for a commit that released no route.
 */
internal fun releaseEndOf(result: CommitResult): AppliedOutcome.ReleaseEnd? =
	(result as? CommitResult.RouteReleased)?.release?.let {
		when {
			it.refused != null -> AppliedOutcome.ReleaseEnd.REFUSED
			it.deferred -> AppliedOutcome.ReleaseEnd.DEFERRED
			else -> AppliedOutcome.ReleaseEnd.RELEASED
		}
	}
