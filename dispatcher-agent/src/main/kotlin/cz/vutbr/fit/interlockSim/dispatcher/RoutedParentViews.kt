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
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionSubject
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/*
 * How the routed drain names a parent in its reports (Issue #1588): by its command, a V1 parent with the wire names of
 * the retired decision type ([recordedAs], Issue #1634), a V2 parent by its own command name.
 */

/**
 * The V2 call this parent stands for, as the model made it (Issue #1630): the call a V2 tool posted with a V1
 * decision ([RoutedDecision.v2Call], V2's `approve_train`), or the call of a V2 command (no decision); `null` for a
 * V1 parent, whose outcome keeps its V1 text.
 */
internal fun RoutedDecision.v2CallOf(): String? =
	v2Call ?: command.takeIf { decision == null }?.let(CommandOutcomeText::callOf)

/** The tool name of this parent's command. */
internal fun RoutedDecision.commandTypeName(): String = command.commandTypeName()

/** The train this parent names, or an empty string (a route-id command names none). */
internal fun RoutedDecision.trainIdOf(): String = command.extractTrainId()

/** The decision kind the run record names this parent by. */
internal fun RoutedDecision.recordedKindOf(): String = command.recordedKind()

/** The subject the run record names this parent by. */
internal fun RoutedDecision.subjectOf(): ActionSubject = command.subject()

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
 * The one outcome line of an emergency `cancel_route` that reached its drain (Issue #1728; ADR part 2 §2.6): the
 * kernel's refusal (rows E0, E1, E4, E5), or what was done (rows E2 and E3).
 */
internal fun emergencyOutcomeOf(
	call: String,
	result: CommitResult,
	id: CommandId,
	tickIndex: Long
): AppliedOutcome.CommandOutcome {
	val denial = denialOf(result)
	val stopped = result as? CommitResult.EmergencyStopped
	val end =
		when {
			stopped != null -> {
				AppliedOutcome.EmergencyEnd.KEPT_ENTERED
			}

			result is CommitResult.RouteReleased -> {
				when (checkNotNull(releaseEndOf(result))) {
					AppliedOutcome.ReleaseEnd.REFUSED -> AppliedOutcome.EmergencyEnd.RELEASE_REFUSED
					AppliedOutcome.ReleaseEnd.DEFERRED -> AppliedOutcome.EmergencyEnd.DEFERRED
					AppliedOutcome.ReleaseEnd.RELEASED -> AppliedOutcome.EmergencyEnd.RELEASED
				}
			}

			// checkNotNull: for a RouteReleased the release half is always one of the three release ends.
			else -> {
				null
			}
		}
	return AppliedOutcome.CommandOutcome(
		call,
		denial == null,
		denial,
		id = id,
		tickIndex = tickIndex,
		emergencyEnd = end,
		stopSignal = stopped?.signal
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

/** The refusal of a routed command the drain did not hand to the per-decision path (stale, or a held replacement). */
internal fun routedRefusalOf(result: CommitResult): Denial =
	when (result) {
		is CommitResult.Refused -> result.denial
		is CommitResult.NotCarried -> result.denial
		else -> error("A routed command was neither carried out nor refused: $result")
	}

/**
 * The record of a routed command the mode gate dropped (Issue #1481): the stamp's only, never reported.
 *
 * Interim value: `NotCarried` with a `DROPPED_INVALID` detail, because the vocabulary has no gate code and a
 * new code would reshape the per-code rows (schema bump). A gate drop is NOT a denial (ADR part 1 §3.2): when
 * #1482 persists the stamps it must not count this stamp as a denial or a `DROPPED_INVALID` refusal; it is
 * recognised by its `NotCarried` result with this detail. `RoutedStampTruthTest` pins the exact value, so a
 * change here is deliberate.
 */
internal fun RoutedDecision.gateDenial(): Denial =
	Denial.Plain(
		DenialCode.DROPPED_INVALID,
		"${recordedKindOf()} was dropped by the dispatcher mode gate and not carried out"
	)
