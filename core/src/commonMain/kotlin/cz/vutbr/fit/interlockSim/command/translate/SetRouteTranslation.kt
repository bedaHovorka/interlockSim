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

/** At most this many alternatives in a refusal (ADR part 2 §2.3, result rules). */
internal const val MAX_ALTERNATIVES: Int = 3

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
		val origins = view.originsOf(train)
		if (origins.isEmpty()) {
			return refused(
				DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION,
				"No route of train '$train' can start where it is now: it is moving and holds no route"
			)
		}
		return planFrom(origins, train, target, via)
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
