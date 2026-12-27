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
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission

/**
 * The detail of an `UNKNOWN_TRAIN` refusal. A V2 refusal detail never repeats a call argument (ADR part 2 §2.3,
 * amendment of 2026-12-14): the outcome line echoes the call, so the detail names only new facts.
 */
internal const val NOT_IN_RUN: String = "no such train in the run"

/** The longest multi-route chain a `set_route` plans (Issue #1639): more routes are refused as not reachable. */
internal const val MAX_CHAIN_ROUTES: Int = 4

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
 * - `via` picks the candidate whose route key has that key alias ([RouteTable.keyAliases], Issue #1639); without
 *   it exactly one candidate must remain, else the command is refused `AMBIGUOUS_TARGET` with at most three key
 *   aliases in key order. A full key given as `via` names no alias and is refused `UNKNOWN_ENDPOINT` with the
 *   aliases. No tie is broken by cost;
 * - the planned route carries its [RoutePrecondition], which the kernel re-checks at the drain (#1465).
 *
 * A target one route from the origin is planned as that elementary route. A target further on is planned as a
 * multi-route chain of route-table routes, at most [MAX_CHAIN_ROUTES] long ([chainTo], Issue #1639): one `SetRoute`
 * per route in travel order, each later one linked to the route before it. A target no chain reaches is refused
 * `TARGET_NOT_NEXT_SECTION` with the targets one route ahead.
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
		if (!view.isKnown(train)) return refused(DenialCode.UNKNOWN_TRAIN, NOT_IN_RUN)
		if (!view.isKnownName(target) && view.isSectionId(target)) {
			return refused(
				DenialCode.ENDPOINT_IS_BLOCK_ID,
				"a track section; name a signal, station track or exit"
			)
		}
		heldRouteRefusal(train, target)?.let { return it }
		val origins = view.originsOf(train)
		if (origins.isEmpty()) {
			return refused(
				DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION,
				"moving and holding no route: no route can start where it is"
			)
		}
		otherExitRefusal(origins, train, target)?.let { return it }
		val planned = planFrom(origins, train, target, via)
		// The checks of the start signal judge the first route; a later route of a chain starts where it ends.
		val setRoute = (planned as? Outcome.Commands)?.commands?.firstOrNull() as? LowLevelCommand.SetRoute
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
			"already held as ${held.routeId}",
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
			"${held.routeId} holds this signal; cancel it",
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
			"its exit is $exit",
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
						DenialCode.HOLDING_FOR_OWN_EXIT -> {
							"waits for its own exit ${refusal.denial.alternatives.firstOrNull()}"
						}

						DenialCode.TRAIN_DWELLING -> {
							refusal.denial.detail
						}

						else -> {
							"the route there does not lead toward its exit"
						}
					},
				alternatives = refusal.denial.alternatives.take(MAX_ALTERNATIVES)
			)
		)
	}

	/**
	 * `reroute(train, target, via?)` (ADR part 2 §2.3): cancel the train's live, unentered route, then set
	 * one to the new target. The set half is the replacement of the cancel: it carries
	 * [LowLevelCommand.SetRoute.afterReleaseOf], so the drain carries it out only when the cancellation went
	 * through at the same drain (refused, the replacement is not carried out; deferred in the approach lock, the
	 * kernel grants it only if it needs none of the locked sections, Issue #1639).
	 */
	fun reroute(command: HighLevelCommand.Reroute): Outcome {
		val train = command.train
		if (!view.isKnown(train)) return refused(DenialCode.UNKNOWN_TRAIN, NOT_IN_RUN)
		val routes = view.routesOf(train)
		val unentered =
			routes.firstOrNull { !it.entered }
				?: return if (routes.isEmpty()) {
					refused(DenialCode.NO_ROUTE_HELD, "holds no route to reroute")
				} else {
					refused(DenialCode.TRAIN_ON_RESERVED_BLOCK, "has entered every route it holds")
				}
		if (routes.last().toName == command.target) {
			return refused(
				DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET,
				"its held route already ends there"
			)
		}
		// Every set_route row but the held-route ones (the held route is the one being released): ADR §2.3.
		val origins = listOf(unentered.fromName)
		otherExitRefusal(origins, train, command.target)?.let { return it }
		val set = planFrom(origins, train, command.target, command.via)
		if (set !is Outcome.Commands) return set
		set.commands
			.filterIsInstance<LowLevelCommand.SetRoute>()
			.firstNotNullOfOrNull { admissionRefusal(train, it) }
			?.let { return it }
		// Only the first route of the replacement waits on the cancellation; a later one waits on the route before it.
		val replacement =
			set.commands.mapIndexed { index, command ->
				if (index == 0 && command is LowLevelCommand.SetRoute) command.copy(afterReleaseOf = unentered.routeId) else command
			}
		return Outcome.Commands(listOf(LowLevelCommand.ReleaseRoute(unentered.routeId, author, parentSeq)) + replacement)
	}

	private fun planFrom(
		origins: List<String>,
		train: String,
		target: String,
		via: String?
	): Outcome {
		if (!view.isKnownName(target)) {
			return refused(DenialCode.UNKNOWN_ENDPOINT, "no signal, station track or exit has this name")
		}
		val fromOrigins = view.routesFrom(origins)
		val candidates = fromOrigins.filter { it.toName == target || it.stationTrackName == target }
		if (candidates.isEmpty()) chainTo(origins, train, target, via)?.let { return it }
		if (candidates.isEmpty()) {
			if (view.searchInconclusive(origins, target)) {
				return refused(
					DenialCode.ROUTE_SEARCH_INCONCLUSIVE,
					"the route search from ${origins.joinToString()} ran over its budget"
				)
			}
			val ahead = fromOrigins.map { it.toName }.distinct().sorted()
			return refused(
				DenialCode.TARGET_NOT_NEXT_SECTION,
				"no route from ${origins.joinToString()}; next targets",
				alternatives = ahead.take(MAX_ALTERNATIVES)
			)
		}
		// Only a refusal lists the aliases: a plan that goes through reads none.
		val aliases = {
			candidates
				.mapNotNull { it.routeKey }
				.distinct()
				.sorted()
				.map { view.routeTable.aliasOf(it) }
		}
		val viaKey = via?.let { view.routeTable.keyOfAlias(it) }
		val chosen = if (via == null) candidates else candidates.filter { viaKey != null && it.routeKey == viaKey }
		return when {
			chosen.isEmpty() -> {
				refused(
					DenialCode.UNKNOWN_ENDPOINT,
					when {
						viaKey != null -> "no route there starts with this alias"
						RouteTable.isKeyAliasShaped(checkNotNull(via)) -> "unknown key alias"
						else -> "via takes a key alias"
					},
					alternatives = aliases().take(MAX_ALTERNATIVES)
				)
			}

			chosen.size > 1 -> {
				refused(
					DenialCode.AMBIGUOUS_TARGET,
					"${chosen.size} routes; pick one as via",
					alternatives = aliases().take(MAX_ALTERNATIVES)
				)
			}

			else -> {
				Outcome.Commands(listOf(setRouteOf(train, chosen.single())))
			}
		}
	}

	/**
	 * A multi-route `set_route` (Issue #1639; traffic-simulation-expert ruling 2026-12-12): when no single route from
	 * an origin reaches [target], the chains of route-table routes that do, each route starting at the signal where
	 * the one before it ends, at most [MAX_CHAIN_ROUTES] long. `null` when no chain reaches it (the caller refuses).
	 *
	 * - `via` names the first route of the chain by its key alias;
	 * - several first routes left: `AMBIGUOUS_TARGET` with their aliases;
	 * - one first route, several ways on after it: `AMBIGUOUS_TARGET` naming the signal where it ends, so the
	 *   dispatcher sets the chain route by route (no tie is broken by cost);
	 * - one chain of a train whose planned stop is pending, with a route after its first station-track route:
	 *   `TRAIN_DWELLING` ([plannedStopRefusal]);
	 * - one chain: one `SetRoute` per route in travel order, each after the first linked to the route before it
	 *   ([LowLevelCommand.SetRoute.afterSetRouteOf]); the drain carries a later route out only after the one before
	 *   it was granted.
	 */
	private fun chainTo(
		origins: List<String>,
		train: String,
		target: String,
		via: String?
	): Outcome? {
		val chains = chainsFrom(origins, target)
		if (chains.isEmpty()) return null
		val viaKey = via?.let { view.routeTable.keyOfAlias(it) }
		val chosen = if (via == null) chains else chains.filter { viaKey != null && it.first().routeKey == viaKey }
		val firstKeys = chains.mapNotNull { it.first().routeKey }.distinct().sorted()
		val firstRoutes = chosen.map { it.first() }.distinct()
		return when {
			chosen.isEmpty() -> {
				refused(
					DenialCode.UNKNOWN_ENDPOINT,
					if (viaKey == null) "via takes a key alias" else "no route there starts with this alias",
					alternatives = firstKeys.map { view.routeTable.aliasOf(it) }.take(MAX_ALTERNATIVES)
				)
			}

			firstRoutes.size > 1 -> {
				refused(
					DenialCode.AMBIGUOUS_TARGET,
					"${firstRoutes.size} routes; pick one as via",
					alternatives = firstKeys.map { view.routeTable.aliasOf(it) }.take(MAX_ALTERNATIVES)
				)
			}

			chosen.size > 1 -> {
				refused(
					DenialCode.AMBIGUOUS_TARGET,
					"several ways on; set the route to the next signal first",
					alternatives = listOf(firstRoutes.single().toName)
				)
			}

			else -> {
				plannedStopRefusal(train, chosen.single()) ?: Outcome.Commands(chainCommands(train, chosen.single()))
			}
		}
	}

	/**
	 * `TRAIN_DWELLING` for the [chain] of a train whose planned stop is still pending
	 * ([PlanningView.awaitsPlannedDeparture]; #1678 chain ruling of the traffic-simulation-expert, 2026-12-15): the
	 * train stands on the first station track it reaches, so its chain ends at the first route that crosses one. A
	 * route after it would be the departure route, locked through the approach and the dwell (a through route for a
	 * stopping train). `null` when the train has no pending stop or the chain ends at that route.
	 */
	private fun plannedStopRefusal(
		train: String,
		chain: List<RouteTableEntry>
	): Outcome? {
		if (!view.awaitsPlannedDeparture(train)) return null
		val stop = chain.indexOfFirst { it.stationTrackName != null }
		if (stop < 0 || stop == chain.lastIndex) return null
		val entry = chain[stop]
		return refused(
			DenialCode.TRAIN_DWELLING,
			"stops on ${entry.stationTrackName} first; set the route to ${entry.toName}",
			alternatives = listOf(entry.toName)
		)
	}

	/**
	 * The route-table chains from [origins] to [target], in table order; a chain never visits a signal twice and never
	 * runs on past an exit other than [target].
	 */
	private fun chainsFrom(
		origins: List<String>,
		target: String
	): List<List<RouteTableEntry>> {
		val chains = mutableListOf<List<RouteTableEntry>>()

		fun extend(chain: List<RouteTableEntry>) {
			val last = chain.last()
			if (last.toName == target || last.stationTrackName == target) {
				chains += chain
				return
			}
			// A route out by another exit ends the chain: the routes from there lead back into the station (KTL B1).
			if (chain.size == MAX_CHAIN_ROUTES || view.isInOut(last.toName)) return
			val visited = chain.map { it.fromName }.toSet() + last.toName
			view.routeTable
				.entriesFrom(last.toName)
				.filter { it.toName !in visited }
				.forEach { extend(chain + it) }
		}
		view.routesFrom(origins).forEach { extend(listOf(it)) }
		return chains
	}

	private fun chainCommands(
		train: String,
		chain: List<RouteTableEntry>
	): List<LowLevelCommand> =
		chain.mapIndexed { index, entry ->
			// A later route is never set without the one before it (Issue #1639): it is linked by that key.
			val after =
				chain.getOrNull(index - 1)?.let { previous ->
					requireNotNull(previous.routeKey) {
						"Route ${previous.fromName} -> ${previous.toName} has no key to chain the next route on"
					}
				}
			setRouteOf(train, entry).copy(afterSetRouteOf = after)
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
