/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.pathfinding.PathCostFunctions
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.SectionCost
import cz.vutbr.fit.interlockSim.ports.SwitchSetting
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import cz.vutbr.fit.interlockSim.util.switchesByStableName

/**
 * Builds the frozen [RouteTable] of one simulation context (Issue #1471).
 *
 * Runs at wiring, on the thread that builds the context, by an explicit call, once per context, before
 * `run()` and before any dispatcher or routing thread starts (the publication contract on [RouteTable]);
 * it walks the thread-confined [navigator] and warms its route cache. Never in a kDisco process or a
 * control step. Production reaches it only through the public entry [buildRouteTable] (Issue #1588).
 *
 * - Elementary pairs come from [ElementaryRouteEnumerator], the walk the conflicting-routes table
 *   reads, so each entry's `routeKey` equals a `TableRoute.key`. A pair is tabled when its search
 *   ran over the node budget, or when it completed with at least one route.
 * - Through pairs are every ordered InOut pair with `from !== to`.
 *
 * Both read the structured bounded search, never `findAllSwitchConstrainedPaths`, which turns an
 * over-budget search into an empty list: an over-budget pair is [RouteLookup.BudgetExceeded],
 * never [RouteLookup.NoRoute] and never left out (#1463).
 */
internal object RouteTableBuilder {
	private const val ELEMENTARY = "elementary"
	private const val THROUGH = "through"
	private val PAIR_ORDER: Comparator<RoutePair> = compareBy<RoutePair> { it.fromName }.thenBy { it.toName }

	/**
	 * Build the table of [environment].
	 *
	 * @param navigator the bounded navigator to search with; the context's own by default
	 * @param platformTrackNames the `Station` platform-track name of each platform-track block
	 * @throws IllegalStateException when [navigator] is no [DefaultTopologyNavigator], or on a
	 *   derivation error of the shared walk (a separator without name or grid location, a block
	 *   without a `sectionId`, a switch the grid does not name)
	 */
	fun build(
		environment: SimulationEnvironment,
		navigator: TopologyNavigator = environment.getRoutingServices().getTopologyNavigator(),
		platformTrackNames: Map<DynamicTrackBlock, String> =
			Station.from(environment).platformTracks.associate { it.block to it.name }
	): RouteTable {
		check(navigator is DefaultTopologyNavigator) {
			"The route table needs the bounded DefaultTopologyNavigator, got ${navigator::class.simpleName}"
		}
		val naming = Naming(environment, platformTrackNames)
		val enumerator = ElementaryRouteEnumerator(environment, navigator, RouteDerivation.ROUTE_TABLE)

		return RouteTable(
			elementaryRoutes(enumerator, naming).sortedByPair(),
			throughRoutes(environment, enumerator, naming).sortedByPair()
		)
	}

	/** The elementary pairs the discovery walk reaches: over-budget pairs and pairs with a route. */
	private fun elementaryRoutes(
		enumerator: ElementaryRouteEnumerator,
		naming: Naming
	): Map<RoutePair, RouteLookup> {
		val routes = mutableMapOf<RoutePair, RouteLookup>()
		for (pair in enumerator.enumerate()) {
			val key = RoutePair(nameOf(pair.start), nameOf(pair.target))
			routes.putNewPair(key, elementaryLookupOf(pair, naming) ?: continue, ELEMENTARY)
		}
		return routes
	}

	/** The answer for one elementary pair, or `null` when its search completed with no route (not tabled). */
	private fun elementaryLookupOf(
		pair: EnumeratedPair,
		naming: Naming
	): RouteLookup? =
		when (val search = pair.search) {
			is RouteSearch.BudgetExceeded -> {
				RouteLookup.BudgetExceeded(search.nodeBudget)
			}

			is RouteSearch.Completed -> {
				pair.routes
					.takeIf { it.isNotEmpty() }
					?.let { routes -> RouteLookup.Found(routes.map { naming.entryOf(it, elementary = true) }) }
			}
		}

	/** The through routes of every ordered InOut pair with `from !== to`. */
	private fun throughRoutes(
		environment: SimulationEnvironment,
		enumerator: ElementaryRouteEnumerator,
		naming: Naming
	): Map<RoutePair, RouteLookup> {
		val throughRoutes = mutableMapOf<RoutePair, RouteLookup>()
		val inOuts = environment.getInOuts().toList()
		for (from in inOuts) {
			for (to in inOuts) {
				if (from === to) continue
				val key = RoutePair(nameOf(from), nameOf(to))
				throughRoutes.putNewPair(key, throughLookupOf(enumerator, naming, from, to), THROUGH)
			}
		}
		return throughRoutes
	}

	/** The answer for one ordered InOut pair: a budget miss, no route, or the routes. */
	private fun throughLookupOf(
		enumerator: ElementaryRouteEnumerator,
		naming: Naming,
		from: DynamicPathSeparator,
		to: DynamicPathSeparator
	): RouteLookup =
		when (val search = enumerator.search(from, to)) {
			is RouteSearch.BudgetExceeded -> {
				RouteLookup.BudgetExceeded(search.nodeBudget)
			}

			is RouteSearch.Completed -> {
				if (search.paths.isEmpty()) {
					RouteLookup.NoRoute
				} else {
					RouteLookup.Found(search.paths.map { naming.entryOf(enumerator.describe(from, to, it), elementary = false) })
				}
			}
		}

	/** A copy of this map in `(fromName, toName)` order. */
	private fun Map<RoutePair, RouteLookup>.sortedByPair(): Map<RoutePair, RouteLookup> =
		entries.sortedWith(compareBy(PAIR_ORDER) { it.key }).associate { it.key to it.value }

	private fun nameOf(separator: PathSeparator): String =
		ElementaryRouteEnumerator.nameOf(separator, RouteDerivation.ROUTE_TABLE)

	/** The value names of one context: section ids, stable switch names and platform-track names. */
	private class Naming(
		environment: SimulationEnvironment,
		private val platformTrackNames: Map<DynamicTrackBlock, String>
	) {
		private val sectionId: Map<DynamicTrackBlock, String> = sectionIdsOf(environment)
		private val switchName: Map<DynamicRailSwitch, String> =
			environment.getRailWayNetGrid().switchesByStableName().associate { (name, switch) -> switch to name }

		fun entryOf(
			route: EnumeratedRoute,
			elementary: Boolean
		): RouteTableEntry {
			val from = nameOf(route.start)
			val to = nameOf(route.target)
			val ids = route.path.map(::idOf)
			return RouteTableEntry(
				fromName = from,
				toName = to,
				routeKey = if (elementary) routeKeyOf(from, to, keySwitchesOf(route, RouteDerivation.ROUTE_TABLE)) else null,
				sectionIds = ids,
				sectionCosts = costsOf(route.start, route.path, ids),
				switchSettings = route.runningPositions.map { SwitchSetting(switchNameOf(it.switch), it.conf) },
				signalNames = route.facingSignals.map(::nameOf),
				stationTrackName = route.path.firstNotNullOfOrNull { platformTrackNames[it] }
			)
		}

		/** The cost of each section, entered from the route's direction ([PathCostFunctions.BY_TRAVEL_TIME]). */
		private fun costsOf(
			start: PathSeparator,
			path: List<TrackSection>,
			ids: List<String>
		): List<SectionCost> {
			var at = start
			return path.zip(ids) { section, id ->
				SectionCost(
					sectionId = id,
					lengthMetres = section.length(),
					maxSpeedMps = section.maxSpeed(at),
					seconds = PathCostFunctions.BY_TRAVEL_TIME.cost(section, at)
				).also { at = section.getSecondEnd(at) }
			}
		}

		private fun idOf(section: TrackSection): String =
			sectionId[section] ?: error("${RouteDerivation.ROUTE_TABLE.errorPrefix} section $section has no sectionId")

		private fun switchNameOf(switch: DynamicPathSeparator): String =
			switchName[switch] ?: error("${RouteDerivation.ROUTE_TABLE.errorPrefix} switch $switch has no stable name")
	}
}

/**
 * Put [lookup] for [pair], which must not be in this map yet: two answers for one pair mean two
 * separators share a name, and the table must not keep only the later one.
 *
 * @param kind `elementary` or `through`, for the message
 * @throws IllegalStateException when [pair] is already in the map; the map keeps the first answer
 */
internal fun MutableMap<RoutePair, RouteLookup>.putNewPair(
	pair: RoutePair,
	lookup: RouteLookup,
	kind: String
) {
	check(pair !in this) {
		"${RouteDerivation.ROUTE_TABLE.errorPrefix} two $kind entries for the pair ${pair.fromName}→${pair.toName}"
	}
	put(pair, lookup)
}
