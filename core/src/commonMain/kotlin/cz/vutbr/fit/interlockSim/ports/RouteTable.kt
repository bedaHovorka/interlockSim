/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

/**
 * The frozen route table of one simulation context (Issue #1471, Goal 9B SP4.5; #1467 spec §7-§8):
 * which routes exist between two points, read without the thread-confined route search of
 * `RouteFinder` or `DefaultTopologyNavigator`. Topology only: anything live (free, reserved,
 * occupied, owner) comes from the per-tick snapshot, which never holds this table.
 *
 * Two pair sets, kept apart:
 * - [routes], the elementary train routes: every signal or InOut start to every target the
 *   discovery walk reaches through the start's forward section; the same route set as the
 *   conflicting-routes table (#1535), each entry with its #1487 [RouteTableEntry.routeKey].
 * - [throughRoutes]: every ordered InOut pair with `from != to`; a through route is a chain of
 *   elementary routes and has no key.
 *
 * Both maps iterate in `(fromName, toName)` `String` order. A pair not in a set is not tabled:
 * [lookup] and [throughLookup] answer `null` for it, never [RouteLookup.NoRoute], and the caller
 * must fail closed.
 *
 * **Publication contract.** The table holds values only (names, ids, enums, numbers) and is
 * immutable. It is built at wiring, on the thread that builds the context, by an explicit call
 * (`buildRouteTable` in `context.navigation`, Issue #1588), once per context, before `run()` and
 * before any dispatcher or routing thread starts; never in a kDisco process or a control step. The
 * consumer holds it in a `val` of an object constructed on that thread before the `Thread.start` of
 * the routing thread (or of a thread that runs the simulation), which gives the happens-before edge.
 * Never build it lazily (and never by a lazy Koin
 * `scoped` get): a lazy initialiser could run first on the routing thread and walk the thread-confined
 * navigator there. A published table comes only from `buildRouteTable`; a table built by hand
 * (tests, [EMPTY]) must never be published to the routing thread. [EMPTY] is the table of the
 * rule-based arms (owner ruling R44), which send no V2 command and no hold.
 *
 * Read-only by contract: the constructor is `internal` and the maps are never exposed as mutable, but
 * do not downcast the returned collections to mutable types.
 *
 * @property routes the elementary routes by `(start, target)`, in `(fromName, toName)` order
 * @property throughRoutes the routes of every ordered InOut pair, in `(fromName, toName)` order
 */
@ConsistentCopyVisibility
data class RouteTable internal constructor(
	val routes: Map<RoutePair, RouteLookup>,
	val throughRoutes: Map<RoutePair, RouteLookup>
) {
	init {
		require(routes.values.none { it is RouteLookup.NoRoute }) {
			"NoRoute occurs only in throughRoutes; an elementary pair without a route is not tabled"
		}
	}

	/**
	 * The station-wide key alias of every distinct route key of [routes] (ADR part 2 §2.3 ruling, Issue #1639):
	 * `K` + the 1-based index of the key in `String` order, for example `K412`, about three tokens instead of the
	 * sixty of a Praha key. Deterministic per table, so a replay on the same table is byte-equal. A V2 dispatcher
	 * sees and types only the alias (`via`, the `AMBIGUOUS_TARGET` alternatives); the translator resolves it with
	 * [keyOfAlias], and every low-level command keeps the full key. Iterates in key order.
	 */
	val keyAliases: Map<String, String> =
		routes.values
			.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
			.mapNotNull { it.routeKey }
			.distinct()
			.sorted()
			.withIndex()
			.associate { (index, key) -> key to "$KEY_ALIAS_PREFIX${index + 1}" }

	private val keysByAlias: Map<String, String> = keyAliases.entries.associate { (key, alias) -> alias to key }

	private val entriesByStart: Map<String, List<RouteTableEntry>> =
		routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }.groupBy { it.fromName }

	/**
	 * The elementary routes that start at [fromName], in table order (Issue #1639: the next routes of a multi-route
	 * chain); empty when none does.
	 */
	fun entriesFrom(fromName: String): List<RouteTableEntry> = entriesByStart[fromName].orEmpty()

	/** The route key of [alias], or `null` when [alias] is not an alias of this table (a full key included). */
	fun keyOfAlias(alias: String): String? = keysByAlias[alias]

	/** The alias of [routeKey]; fails when the key is not a key of this table. */
	fun aliasOf(routeKey: String): String =
		requireNotNull(keyAliases[routeKey]) { "Route key '$routeKey' is not a key of this route table" }

	/** The elementary pairs, in `(fromName, toName)` order; a read-only view, do not downcast it to a mutable type. */
	val pairs: Set<RoutePair> get() = routes.keys

	/** The elementary routes from [fromName] to [toName], or `null` when the pair is not tabled. */
	fun lookup(
		fromName: String,
		toName: String
	): RouteLookup? = routes[RoutePair(fromName, toName)]

	/** The through routes from InOut [fromName] to InOut [toName], or `null` when the pair is not tabled. */
	fun throughLookup(
		fromName: String,
		toName: String
	): RouteLookup? = throughRoutes[RoutePair(fromName, toName)]

	/**
	 * The first route offered to a queued train that waits at [entryInOutName] (Issue #1415): the
	 * first entry, in search order (the order `reservePathToAnyNextSemaphore` tries), of the
	 * [lookup] of the one elementary pair that starts at the entry. An InOut has one next track
	 * section; on the shipped stations it has one next semaphore (`RouteTableEntryFromInOutTest`), so
	 * the pair is unique there. Where there are two (the full Praha fixture, `S-Vin-1`) this returns
	 * `null`.
	 *
	 * Fails closed with `null`, never a guess: a blank entry, no pair or more than one pair starting
	 * at it, or a lookup that is not [RouteLookup.Found].
	 */
	fun firstOfferedEntryRoute(entryInOutName: String): RouteTableEntry? {
		if (entryInOutName.isBlank()) return null
		val next = pairs.singleOrNull { it.fromName == entryInOutName } ?: return null
		return (lookup(entryInOutName, next.toName) as? RouteLookup.Found)?.routes?.first()
	}

	companion object {
		/** The prefix of a key alias ([keyAliases]). */
		const val KEY_ALIAS_PREFIX: String = "K"

		/**
		 * Whether [text] has the shape of a key alias, [KEY_ALIAS_PREFIX] and digits, whether or not a table has it:
		 * the translator tells an unknown alias (`K99999`) from a `via` that is no alias at all.
		 */
		fun isKeyAliasShaped(text: String): Boolean =
			text.length > KEY_ALIAS_PREFIX.length &&
				text.startsWith(KEY_ALIAS_PREFIX) &&
				text.drop(KEY_ALIAS_PREFIX.length).all { it.isDigit() }

		/** A table with no pair. */
		val EMPTY = RouteTable(emptyMap(), emptyMap())
	}
}

/** An ordered pair of separator names: a signal or InOut start and its target. */
data class RoutePair(
	val fromName: String,
	val toName: String
)

/** The answer of the route table for one tabled pair. */
sealed interface RouteLookup {
	/**
	 * The routes of the pair, in the order the bounded search returns them, never re-sorted.
	 *
	 * @property routes non-empty
	 */
	data class Found(
		val routes: List<RouteTableEntry>
	) : RouteLookup {
		init {
			require(routes.isNotEmpty()) { "A found route lookup needs at least one route; a pair without a route is NoRoute" }
		}
	}

	/** The search completed and found no route; occurs only in [RouteTable.throughRoutes]. */
	data object NoRoute : RouteLookup

	/**
	 * The search ran over its node budget (the #1463 case): no answer about the pair, never read as
	 * [NoRoute].
	 *
	 * @property budget the node budget that was exhausted
	 */
	data class BudgetExceeded(
		val budget: Int
	) : RouteLookup
}

/**
 * One route of the table.
 *
 * @property fromName the start signal or InOut
 * @property toName the target signal or InOut
 * @property routeKey the #1487 key, byte-identical to the conflicting-routes table's; `null`
 *   exactly on a through entry
 * @property sectionIds the `sectionId`s (`BlockOccupancyReading.sectionId`) of the route, in travel order
 * @property sectionCosts one per [sectionIds] element, in the same order (#1488 §1)
 * @property switchSettings the switch positions in travel order; a switch wired on two legs only
 *   has no position choice and is left out (on an elementary entry: exactly the switches of [routeKey])
 * @property signalNames the signals that face the train where the route reaches them, in travel
 *   order, the start excluded
 * @property stationTrackName the `Station` platform-track name (`k1`, ...) of the first platform
 *   track the route crosses, or `null` when it crosses none
 */
data class RouteTableEntry(
	val fromName: String,
	val toName: String,
	val routeKey: String?,
	val sectionIds: List<String>,
	val sectionCosts: List<SectionCost>,
	val switchSettings: List<SwitchSetting>,
	val signalNames: List<String>,
	val stationTrackName: String?
)

/**
 * The static travel cost of one section entered from the route's direction.
 *
 * @property sectionId the `sectionId` (`BlockOccupancyReading.sectionId`) of the section
 * @property lengthMetres the section length
 * @property maxSpeedMps the speed limit entered from the route's direction
 * @property seconds `PathCostFunctions.BY_TRAVEL_TIME` of the section from that direction
 */
data class SectionCost(
	val sectionId: String,
	val lengthMetres: Double,
	val maxSpeedMps: Double,
	val seconds: Double
)
