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
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.util.DynamicWrapperUtils
import cz.vutbr.fit.interlockSim.util.Point
import cz.vutbr.fit.interlockSim.util.cellsOfType

/**
 * The table that runs the shared route walk: it labels the walk's errors and its discovery log lines,
 * so a failure names the table that hit it.
 *
 * @property caller the label of the discovery log lines
 * @property errorPrefix the first words of every derivation error message
 */
internal enum class RouteDerivation(
	val caller: String,
	val errorPrefix: String
) {
	/** The conflicting-routes table (#1535). */
	CONFLICT_TABLE("ConflictingRoutesTable", "Conflict table derivation error:"),

	/** The route table (#1471). */
	ROUTE_TABLE("RouteTableBuilder", "Route table derivation error:")
}

/**
 * The position a route needs at one switch it runs over.
 *
 * @property switch the dynamic switch separator, as the route reaches it
 * @property static the static switch; its [RailSwitch.getName] is the #1487 key name
 * @property conf the position that joins the route's arrival and departure legs
 */
internal data class RunningPosition(
	val switch: DynamicPathSeparator,
	val static: RailSwitch,
	val conf: RailSwitch.Conf
)

/**
 * One switch-legal path read in travel order: the parts both route tables name in their own way.
 *
 * @property start the dynamic start separator
 * @property target the dynamic end separator
 * @property path the track sections in travel order
 * @property entries for each of [path], the grid point of the end the path enters it at
 * @property runningPositions the switch positions in travel order; a switch wired on two legs only
 *   has no position choice and is left out
 * @property facingSignals the signals that face the train where the path reaches them, in travel
 *   order, the start excluded; an elementary route has only its end signal here
 */
internal data class EnumeratedRoute(
	val start: DynamicPathSeparator,
	val target: DynamicPathSeparator,
	val path: List<TrackSection>,
	val entries: List<Point>,
	val runningPositions: List<RunningPosition>,
	val facingSignals: List<DynamicPathSeparator>
)

/**
 * The outcome of one `(start, target)` search of the elementary walk.
 *
 * @property search the bounded search outcome, as the navigator answered it
 * @property routes the routes kept, in search order; empty on [RouteSearch.BudgetExceeded]
 */
internal data class EnumeratedPair(
	val start: DynamicPathSeparator,
	val target: DynamicPathSeparator,
	val search: RouteSearch,
	val routes: List<EnumeratedRoute>
)

/**
 * The elementary train routes of a static network (Issue #1471, shared with #1535): from every
 * signal or InOut start, through the start's forward section, to every target the discovery walk
 * reaches ([ReservationTargetDiscovery.rawTargetsVia]), over every switch-legal path the bounded
 * search returns that leaves through the forward section, passes no InOut and no signal facing the
 * train, and ends at an InOut or at a signal facing the train (G8).
 *
 * It names no section: [ConflictingRoutesTable] names them by `stableBlockId`, [RouteTableBuilder]
 * by `sectionId`. It reads only the static network and the navigator's route search; it must run
 * on the thread that owns [navigator].
 *
 * A [navigator] that is not a [DefaultTopologyNavigator] (a test double) has no structured outcome:
 * its list is read as a [RouteSearch.Completed].
 */
internal class ElementaryRouteEnumerator(
	private val environment: SimulationEnvironment,
	private val navigator: TopologyNavigator,
	private val derivation: RouteDerivation
) {
	private val errorPrefix = derivation.errorPrefix

	private val grid = environment.getRailWayNetGrid()

	/** Every `(start, target)` pair of the walk, starts in grid-scan then InOut order, targets in walk order. */
	fun enumerate(): List<EnumeratedPair> {
		val discovery = ReservationTargetDiscovery(navigator, environment)
		val starts: List<OrientedPathSeparator> = grid.cellsOfType<DynamicRailSemaphore>() + environment.getInOuts()
		val pairs = mutableListOf<EnumeratedPair>()
		for (start in starts) {
			val (dynamicStart, forward) =
				discovery.resolveForwardSection(start, derivation.caller, warnOnMiss = false) ?: continue
			val dynamic = environment.toDynamic(dynamicStart)
			for (target in discovery.rawTargetsVia(dynamicStart, forward)) {
				val search = search(dynamicStart, target)
				val routes =
					(search as? RouteSearch.Completed)
						?.paths
						?.filter { it.isNotEmpty() && it.first() == forward && isElementary(dynamicStart, it) }
						?.map { describe(dynamic, target, it) }
						.orEmpty()
				pairs += EnumeratedPair(dynamic, target, search, routes)
			}
		}
		return pairs
	}

	/** The bounded search from [start] to [target], as a structured outcome. */
	fun search(
		start: PathSeparator,
		target: PathSeparator
	): RouteSearch =
		(navigator as? DefaultTopologyNavigator)?.switchConstrainedRouteSearch(start, target, DEFAULT_MAX_PATH_DEPTH)
			?: RouteSearch.Completed(navigator.findAllSwitchConstrainedPaths(start, target, DEFAULT_MAX_PATH_DEPTH), 0)

	/**
	 * Read [path] from [start] to [target] in travel order.
	 *
	 * @throws IllegalStateException when a separator has no grid location or a switch joins no
	 *   position between two legs of the path
	 */
	fun describe(
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		path: List<TrackSection>
	): EnumeratedRoute {
		val entries = mutableListOf<Point>()
		val positions = mutableListOf<RunningPosition>()
		val signals = mutableListOf<DynamicPathSeparator>()
		var at: PathSeparator = start
		for ((index, section) in path.withIndex()) {
			entries += grid.getLocation(environment.toDynamic(at)) ?: error("$errorPrefix $at has no grid location")
			val reached = section.getSecondEnd(at)
			if (DynamicWrapperUtils.unwrapToStatic(reached) !is RailSwitch && facesTrain(reached, section)) {
				signals += environment.toDynamic(reached)
			}
			path.getOrNull(index + 1)?.let { next -> runningPosition(reached, section, next)?.let(positions::add) }
			at = reached
		}
		return EnumeratedRoute(start, target, path, entries, positions, signals)
	}

	/**
	 * Whether [path] from [start] is one route: it passes switches and signals that do not face the
	 * train, never an InOut, and ends at an InOut or at a signal facing the train (G8).
	 */
	private fun isElementary(
		start: PathSeparator,
		path: List<TrackSection>
	): Boolean {
		var at: PathSeparator = start
		for ((index, section) in path.withIndex()) {
			val reached = section.getSecondEnd(at)
			val last = index == path.lastIndex
			val static = DynamicWrapperUtils.unwrapToStatic(reached)
			val ok =
				when {
					static is InOut -> last
					last -> facesTrain(reached, section)
					static is RailSwitch -> true
					else -> !facesTrain(reached, section)
				}
			if (!ok) return false
			at = reached
		}
		return true
	}

	/** Whether [reached] is an oriented separator (no InOut) that faces the train arriving over [arrival] (G8). */
	private fun facesTrain(
		reached: PathSeparator,
		arrival: TrackSection
	): Boolean {
		val static = DynamicWrapperUtils.unwrapToStatic(reached)
		return static !is InOut &&
			reached is OrientedPathSeparator &&
			semaphoreFacesArrivalVia(environment, environment.toDynamic(reached) as OrientedPathSeparator, arrival) == true
	}

	/**
	 * The position the route needs at [reached] between [arrival] and [departure], or `null` when
	 * [reached] is not a switch or is wired on two legs only (no position choice).
	 */
	private fun runningPosition(
		reached: PathSeparator,
		arrival: TrackSection,
		departure: TrackSection
	): RunningPosition? {
		val switch = DynamicWrapperUtils.unwrapToStatic(reached) as? RailSwitch ?: return null
		val dynamic = environment.toDynamic(reached)
		val location = grid.getLocation(dynamic) ?: error("$errorPrefix $reached has no grid location")
		if (environment.getGraph().assignedEdges(location).size <= TWO_LEGS) return null
		val from = arrivalSegmentAt(environment, dynamic, arrival)
		val to = arrivalSegmentAt(environment, dynamic, departure)
		return RunningPosition(dynamic, switch, switchPosition(switch, from, to, errorPrefix))
	}

	companion object {
		/** A switch wired on at most this many legs has no position choice. */
		private const val TWO_LEGS = 2

		/**
		 * The static name of [separator] (the separator names of #1487).
		 *
		 * @throws IllegalStateException when the separator has no name; the message names [derivation]
		 */
		fun nameOf(
			separator: PathSeparator,
			derivation: RouteDerivation
		): String =
			(DynamicWrapperUtils.unwrapToStatic(separator) as? NodeCell)?.getName()?.takeIf { it.isNotBlank() }
				?: error("${derivation.errorPrefix} separator $separator has no name")
	}
}

/**
 * The route key `from→to[sw1:POS,sw2:POS…]` (spec #1487 Question 2), [switches] in `String` order;
 * [TableRoute.key] and the route-table `routeKey` both read it, so the two are byte-identical.
 */
internal fun routeKeyOf(
	from: String,
	to: String,
	switches: Map<String, RailSwitch.Conf>
): String {
	val switchEntries = switches.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
	return "$from→$to[$switchEntries]"
}

/**
 * The running positions of [route] by static switch name, in `String` order: the switch part of the
 * #1487 key.
 *
 * @throws IllegalStateException when the route runs over one switch twice; the message names [derivation]
 */
internal fun keySwitchesOf(
	route: EnumeratedRoute,
	derivation: RouteDerivation
): Map<String, RailSwitch.Conf> {
	val switches = mutableMapOf<String, RailSwitch.Conf>()
	val label = {
		val from = ElementaryRouteEnumerator.nameOf(route.start, derivation)
		"from $from to ${ElementaryRouteEnumerator.nameOf(route.target, derivation)}"
	}
	for (position in route.runningPositions) {
		recordRunningPosition(switches, position.static.getName(), position.conf, derivation.errorPrefix, label)
	}
	return switches.entries.sortedBy { it.key }.associate { it.key to it.value }
}
