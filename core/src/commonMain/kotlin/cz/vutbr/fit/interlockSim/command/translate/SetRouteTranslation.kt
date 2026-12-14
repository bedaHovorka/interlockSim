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
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission

/** At most this many alternatives in a refusal (ADR part 2 §2.3, result rules). */
internal const val MAX_ALTERNATIVES: Int = 3

/** The verdicts of [RouteRequestAdmission.admits] a V2 `set_route` takes over (#1588; `TRAIN_DWELLING` #1590). */
private val ADMISSION_CODES =
	setOf(DenialCode.HOLDING_FOR_OWN_EXIT, DenialCode.TARGET_NOT_TOWARD_OWN_EXIT, DenialCode.TRAIN_DWELLING)

/**
 * The V2 `set_route(train, target, via?)` and `reroute(train, target, via?)` translations (ADR part 2 §2.3,
 * §2.4), against the route table:
 *
 * - the origin is worked out from the snapshot ([PlanningView.originsOf]); no V2 command names one;
 * - the candidates are the elementary routes from an origin that end at [target] or cross the station
 *   track [target];
 * - `via` picks the candidate with that route key; without it exactly one candidate must remain, else the
 *   command is refused `AMBIGUOUS_TARGET` with at most three keys in key order. No tie is broken by cost;
 * - the planned route carries its [RoutePrecondition], which the kernel re-checks at the drain (#1465).
 *
 * Only elementary routes (one route from the origin) are planned here; a target further on is refused
 * `TARGET_NOT_NEXT_SECTION` with the targets one route ahead. Multi-route chains are a later V2 leaf (SP11).
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
internal class SetRouteTranslation(
	private val view: PlanningView,
	private val author: ActionAuthor?,
	private val parentSeq: Long
) {
	fun setRoute(
		train: String,
		target: String,
		via: String?
	): Outcome {
		if (!view.isKnown(train)) return refused(DenialCode.UNKNOWN_TRAIN, "Unknown train '$train'")
		if (!view.isKnownName(target) && view.isSectionId(target)) {
			return refused(
				DenialCode.ENDPOINT_IS_BLOCK_ID,
				"'$target' is a track section; name a signal, a station track or the train's exit"
			)
		}
		heldRouteRefusal(train, target)?.let { return it }
		val origins = view.originsOf(train)
		if (origins.isEmpty()) {
			return refused(
				DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION,
				"No route of train '$train' can start where it is now: it is moving and holds no route"
			)
		}
		otherExitRefusal(origins, train, target)?.let { return it }
		val planned = planFrom(origins, train, target, via)
		val setRoute = (planned as? Outcome.Commands)?.commands?.singleOrNull() as? LowLevelCommand.SetRoute
		return setRoute?.let { admissionRefusal(train, it) ?: differentTargetRefusal(train, it) } ?: planned
	}

	/**
	 * `ROUTE_ALREADY_HELD_TO_SAME_TARGET` (#1488 O-h, ADR part 2 §2.3): a live route of [train] already ends at
	 * [target], or crosses the station track [target].
	 */
	private fun heldRouteRefusal(
		train: String,
		target: String
	): Outcome? {
		val held =
			view.routesOf(train).firstOrNull { route ->
				route.toName == target ||
					view.elementaryEntries().any {
						it.stationTrackName == target && it.fromName == route.fromName && it.toName == route.toName
					}
			} ?: return null
		return refused(
			DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET,
			"Train '$train' already holds route ${held.routeId} to $target",
			alternatives = listOf(held.routeId)
		)
	}

	/**
	 * `ROUTE_HELD_TO_DIFFERENT_TARGET`: [train] holds an unentered live route from the start signal of [planned]
	 * to another target. One start signal sets one route; the model cancels or reroutes first.
	 */
	private fun differentTargetRefusal(
		train: String,
		planned: LowLevelCommand.SetRoute
	): Outcome? {
		val held =
			view.routesOf(train).firstOrNull { !it.entered && it.fromName == planned.fromName } ?: return null
		return refused(
			DenialCode.ROUTE_HELD_TO_DIFFERENT_TARGET,
			"Train '$train' holds route ${held.routeId} from ${held.fromName} to ${held.toName}; cancel it first",
			alternatives = listOf(held.routeId)
		)
	}

	/**
	 * `TARGET_NOT_TRAIN_DESTINATION`: [target] is a station exit other than [train]'s own, and no input of the
	 * train at its origin lists it one section ahead (the other exit track of its own line, which
	 * [RouteRequestAdmission.admits] judges, Issue #1299).
	 */
	private fun otherExitRefusal(
		origins: List<String>,
		train: String,
		target: String
	): Outcome? {
		val exit = view.exitOf(train)
		if (exit == null || target == exit || !view.isInOut(target)) return null
		val inputs = view.snapshot.innerBlockInputs + view.snapshot.outerBlockInputs
		if (RouteRequestAdmission.listsStationExit(inputs, train, origins, target)) return null
		return refused(
			DenialCode.TARGET_NOT_TRAIN_DESTINATION,
			"Train '$train' runs to $exit, not to $target",
			alternatives = listOf(exit)
		)
	}

	/**
	 * `HOLDING_FOR_OWN_EXIT` and `TARGET_NOT_TOWARD_OWN_EXIT` of [RouteRequestAdmission.admits] (Issue #1461) for
	 * the [planned] route, and its `TRAIN_DWELLING` (Issue #1590 decision 6): a train in its planned dwell gets no
	 * route beyond its departure signal before the ready second, the same verdict V1's `NextSectionTargets` gives;
	 * the rule's own detail (it names the ready second once known) is kept. Its `TARGET_NOT_NEXT_SECTION` verdict
	 * is not taken: the route table decides reachability here.
	 */
	private fun admissionRefusal(
		train: String,
		planned: LowLevelCommand.SetRoute
	): Outcome? {
		val refusal =
			RouteRequestAdmission.admits(
				view.snapshot.innerBlockInputs,
				view.snapshot.outerBlockInputs,
				train,
				planned.fromName,
				planned.toName
			) ?: return null
		if (refusal.denial.code !in ADMISSION_CODES) return null
		return Outcome.Refused(
			refusal.denial.copy(
				detail =
					when (refusal.denial.code) {
						DenialCode.HOLDING_FOR_OWN_EXIT ->
							"Train '$train' waits for its own exit ${refusal.denial.alternatives.firstOrNull()}"
						DenialCode.TRAIN_DWELLING -> refusal.denial.detail
						else -> "${planned.toName} does not lead toward the exit of train '$train'"
					},
				alternatives = refusal.denial.alternatives.take(MAX_ALTERNATIVES)
			)
		)
	}

	/**
	 * `reroute(train, target, via?)` (ADR part 2 §2.3): cancel the train's live, unentered route, then set
	 * one to the new target. The set half is the replacement of the cancel: it carries
	 * [LowLevelCommand.SetRoute.afterReleaseOf], so the drain carries it out only when the cancellation
	 * completed at the same drain (deferred or refused, the replacement is not carried out).
	 */
	fun reroute(command: HighLevelCommand.Reroute): Outcome {
		val train = command.train
		if (!view.isKnown(train)) return refused(DenialCode.UNKNOWN_TRAIN, "Unknown train '$train'")
		val routes = view.routesOf(train)
		val unentered =
			routes.firstOrNull { !it.entered }
				?: return if (routes.isEmpty()) {
					refused(DenialCode.NO_ROUTE_HELD, "Train '$train' holds no route to reroute")
				} else {
					refused(DenialCode.TRAIN_ON_RESERVED_BLOCK, "Train '$train' has entered every route it holds")
				}
		if (routes.last().toName == command.target) {
			return refused(
				DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET,
				"Train '$train' already holds a route to ${command.target}"
			)
		}
		val set = planFrom(listOf(unentered.fromName), train, command.target, command.via)
		if (set !is Outcome.Commands) return set
		val replacement =
			set.commands.map { command ->
				when (command) {
					is LowLevelCommand.SetRoute -> command.copy(afterReleaseOf = unentered.routeId)
					else -> command
				}
			}
		return Outcome.Commands(listOf(LowLevelCommand.ReleaseRoute(unentered.routeId, author, parentSeq)) + replacement)
	}

	private fun planFrom(
		origins: List<String>,
		train: String,
		target: String,
		via: String?
	): Outcome {
		if (!view.isKnownName(target)) return refused(DenialCode.UNKNOWN_ENDPOINT, "Unknown target '$target'")
		val fromOrigins = view.routesFrom(origins)
		val candidates = fromOrigins.filter { it.toName == target || it.stationTrackName == target }
		if (candidates.isEmpty()) {
			if (view.searchInconclusive(origins, target)) {
				return refused(
					DenialCode.ROUTE_SEARCH_INCONCLUSIVE,
					"The route search from ${origins.joinToString()} to $target ran over its budget"
				)
			}
			val ahead = fromOrigins.map { it.toName }.distinct().sorted()
			return refused(
				DenialCode.TARGET_NOT_NEXT_SECTION,
				"No route from ${origins.joinToString()} reaches $target; the targets one route ahead are listed",
				alternatives = ahead.take(MAX_ALTERNATIVES)
			)
		}
		val keys = candidates.mapNotNull { it.routeKey }.distinct().sorted()
		val chosen = if (via == null) candidates else candidates.filter { it.routeKey == via }
		return when {
			chosen.isEmpty() ->
				refused(
					DenialCode.UNKNOWN_ENDPOINT,
					"No route to $target starts with the route key '$via'",
					alternatives = keys.take(MAX_ALTERNATIVES)
				)
			chosen.size > 1 ->
				refused(
					DenialCode.AMBIGUOUS_TARGET,
					"${chosen.size} routes reach $target; name one with via",
					alternatives = keys.take(MAX_ALTERNATIVES)
				)
			else -> Outcome.Commands(listOf(setRouteOf(train, chosen.single())))
		}
	}

	private fun setRouteOf(
		train: String,
		entry: RouteTableEntry
	): LowLevelCommand.SetRoute {
		require(view.tick > 0L) { "A V2 route is planned on a published snapshot; tick ${view.tick} is the empty one" }
		return LowLevelCommand.SetRoute(
			train = train,
			fromName = entry.fromName,
			toName = entry.toName,
			routeKey = entry.routeKey,
			precondition =
				RoutePrecondition(
					snapshotTick = view.tick,
					routeKey = entry.routeKey,
					fromName = entry.fromName,
					sectionIds = entry.sectionIds,
					switchSettings = entry.switchSettings
				),
			countsBlockTransition = false,
			author = author,
			parentSeq = parentSeq
		)
	}
}

/** A pre-check refusal with [code], [detail] and [alternatives]. */
internal fun refused(
	code: DenialCode,
	detail: String,
	alternatives: List<String> = emptyList()
): Outcome = Outcome.Refused(Denial.Plain(code, detail, alternatives = alternatives))
