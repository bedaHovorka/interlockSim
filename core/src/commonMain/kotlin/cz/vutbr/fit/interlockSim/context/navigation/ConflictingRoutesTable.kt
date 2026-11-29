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
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.DynamicWrapperUtils
import cz.vutbr.fit.interlockSim.util.Point
import cz.vutbr.fit.interlockSim.util.cellsOfType

/**
 * The conflict types of spec #1487 Section 1, with their letter. (a)-(d) are derived; (e) flank
 * and (f) overlap are never derived and appear only as table-level [ModelStatus.NOT_MODELLED].
 */
internal enum class ConflictType(
	val code: Char
) {
	/** (a) The two routes have a track section in common. */
	SHARED_SECTION('a'),

	/** (b) The two routes need one switch in different positions. */
	SWITCH_POSITION('b'),

	/** (c) The two routes cross on a diamond; derived from the grid geometry, never enforced. */
	CROSSING('c'),

	/** (d) The two routes run over a shared section in opposite directions; refines (a). */
	OPPOSING('d'),

	/** (e) Flank protection (*odvratná výhybka*): not modelled (limitation B2). */
	FLANK('e'),

	/** (f) Overlap behind the end signal: not modelled (limitation B3). */
	OVERLAP('f')
}

/** The table-level status of a conflict type the model cannot express. */
internal enum class ModelStatus {
	NOT_MODELLED
}

/**
 * One train route of the table (spec #1487 Question 1).
 *
 * @property from name of the start signal or InOut
 * @property to name of the end signal or InOut
 * @property fromIsInOut whether the route starts at an InOut
 * @property toIsInOut whether the route ends at an InOut
 * @property sections the track-section names in travel order
 * @property entries for each of [sections], the grid point of the end the route enters it at
 *   (the travel direction on that section)
 * @property switches the running switch positions, by switch name in `String` order; a switch wired
 *   on two legs only has no position choice and is left out
 */
internal data class TableRoute(
	val from: String,
	val to: String,
	val fromIsInOut: Boolean,
	val toIsInOut: Boolean,
	val sections: List<String>,
	val entries: List<Point>,
	val switches: Map<String, RailSwitch.Conf>
) {
	/** The switch part of [key]: `name:POS,name:POS`, in `String` order. */
	private val switchEntries: String = switches.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }

	/** The route key `from→to[sw1:POS,sw2:POS…]` (spec #1487 Question 2), switches in `String` order. */
	val key: String = "$from→$to[$switchEntries]"

	/** The entry point of each section, by section name; built once because every pair test reads it. */
	val entryBySection: Map<String, Point> = sections.zip(entries).toMap()
}

/**
 * One unordered conflicting pair (spec #1487 Section 4), with [routeA] < [routeB] by `String.compareTo`.
 *
 * @property types the non-empty subset of {a, b, c, d} that applies
 * @property sharedSections the track sections behind (a)/(d), sorted
 * @property switches the switches behind (b) as `name:POS_A/POS_B`, sorted
 * @property crossings the crossing section pairs behind (c), sorted
 * @property enforced `true` iff [types] contains (a), (b) or (d): the reservation path refuses the pair
 * @property lineTrack `true` iff the pair shares at least one section and every shared section is an InOut
 *   line section (Question 4); `false` for a (c)-only row
 */
internal data class ConflictRow(
	val routeA: String,
	val routeB: String,
	val types: Set<ConflictType>,
	val sharedSections: List<String>,
	val switches: List<String>,
	val crossings: List<Pair<String, String>>,
	val enforced: Boolean,
	val lineTrack: Boolean
) {
	/** The pair key `routeA|routeB`, symmetric by construction. */
	val pairKey: String = "$routeA|$routeB"
}

/** A track section as the straight grid segment between its two end cells. */
internal data class NamedSegment(
	val name: String,
	val from: Point,
	val to: Point
)

/**
 * The conflicting-routes table, *nepřátelské jízdní cesty* (Issue #1535, spec #1487): every pair of
 * train routes that the interlocking may not have set at the same time, derived only from the static
 * network.
 *
 * Built by [derive] on a freshly loaded context with no train. The derivation reads cells, sections,
 * switch configurations, signal orientation and grid coordinates; it never reads block states,
 * current switch positions, the reservation registry, trains or the clock. Of the discovery code it
 * calls only [ReservationTargetDiscovery.resolveForwardSection],
 * [ReservationTargetDiscovery.findNextSemaphoresVia] and
 * [TopologyNavigator.findAllSwitchConstrainedPaths] (with [semaphoreFacesArrivalVia] for the facing
 * test), so the route set is the one the reservation path can set.
 *
 * The table changes nothing: it does not change what the reservation path refuses (#1442 non-goal).
 * An absent pair means "not in conflict as far as the model can tell", never "safe to set now".
 *
 * @property routes every train route, in key order
 * @property rows every conflicting pair, in pair-key order
 * @property sectionNames every track-section name of the network, in `String` order
 * @property lineSections the sections with an InOut at one end
 * @property crossingSectionPairs the section pairs whose segments properly cross, each pair and the
 *   list in `String` order
 */
internal class ConflictingRoutesTable private constructor(
	val routes: List<TableRoute>,
	val rows: List<ConflictRow>,
	val sectionNames: List<String>,
	val lineSections: Set<String>,
	val crossingSectionPairs: List<Pair<String, String>>
) {
	/** The table-level markers of the types the model cannot express: flank (e) and overlap (f). */
	val notModelled: Map<ConflictType, ModelStatus> =
		mapOf(ConflictType.FLANK to ModelStatus.NOT_MODELLED, ConflictType.OVERLAP to ModelStatus.NOT_MODELLED)

	private val rowByPairKey: Map<String, ConflictRow> = rows.associateBy { it.pairKey }

	/**
	 * The row of the pair ([keyA], [keyB]) in either order, or `null` when the two do not conflict.
	 * Pair keys join the route keys with `|`, so keys must not contain it — the generator's signal and
	 * InOut names on the shipped networks never do.
	 */
	fun conflictBetween(
		keyA: String,
		keyB: String
	): ConflictRow? = if (keyA < keyB) rowByPairKey["$keyA|$keyB"] else rowByPairKey["$keyB|$keyA"]

	companion object {
		private const val CALLER = "ConflictingRoutesTable"
		private const val UNKNOWN_SECTION = "unknown"

		/** A track section has two end cells. */
		private const val SECTION_ENDS = 2

		/** A switch wired on at most this many legs has no position choice. */
		private const val TWO_LEGS = 2

		/**
		 * Derive the table of [environment], a freshly loaded context with no train, using [navigator]
		 * for the route variants.
		 *
		 * @throws IllegalStateException on a derivation error: a graph block with a missing, duplicated
		 *   or `"unknown"` section name, or an end-cell count other than two; a collinear overlap or a
		 *   section that passes through a node cell; a route over a section that is no graph block; a
		 *   separator with no name or grid location; a switch joining no position between two route
		 *   legs; or a duplicated route key or one route over one switch twice
		 */
		fun derive(
			environment: SimulationEnvironment,
			navigator: TopologyNavigator
		): ConflictingRoutesTable {
			val sections = namedSections(environment)
			val sectionName: Map<DynamicTrackBlock, String> = sections.associate { it.first to it.second.name }
			val lineSections =
				sections
					.filter { (block, _) -> block.ends().any { DynamicWrapperUtils.unwrapToStatic(it) is InOut } }
					.map { it.second.name }
					.toSet()
			val crossings = findSectionCrossings(sections.map { it.second }, environment.getGraph().nodeSet())
			val routes = deriveRoutes(environment, navigator, sectionName)
			val rows = mutableListOf<ConflictRow>()
			for (i in routes.indices) {
				for (j in i + 1 until routes.size) {
					conflictRow(routes[i], routes[j], lineSections, crossings)?.let(rows::add)
				}
			}
			return ConflictingRoutesTable(routes, rows, sections.map { it.second.name }, lineSections, crossings)
		}

		/** Every graph block with its name and grid segment, in name order; names must be unique. */
		private fun namedSections(environment: SimulationEnvironment): List<Pair<DynamicTrackBlock, NamedSegment>> {
			val graph = environment.getGraph()
			val ends = mutableMapOf<DynamicTrackBlock, MutableList<Point>>()
			for (node in graph.nodeSet()) {
				for (block in graph.assignedEdges(node).values) {
					ends.getOrPut(block) { mutableListOf() }.add(node)
				}
			}
			val named =
				ends
					.map { (block, points) ->
						val name = BlockIdentity.stableBlockId(block)
						check(name != UNKNOWN_SECTION) { "$ERROR track section at $points has no name" }
						check(points.size == SECTION_ENDS) { "$ERROR track section $name has ${points.size} end cells" }
						block to NamedSegment(name, points[0], points[1])
					}.sortedBy { it.second.name }
			requireDistinctSorted(named.map { it.second.name }, "track sections are named")
			return named
		}

		/** Every route from every start, in key order (Question 1). */
		private fun deriveRoutes(
			environment: SimulationEnvironment,
			navigator: TopologyNavigator,
			sectionName: Map<DynamicTrackBlock, String>
		): List<TableRoute> {
			val discovery = ReservationTargetDiscovery(navigator, environment)
			val starts: List<OrientedPathSeparator> =
				environment.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>() + environment.getInOuts()
			val routes = mutableListOf<TableRoute>()
			for (start in starts) {
				val (dynamicStart, forward) =
					discovery.resolveForwardSection(start, CALLER, warnOnMiss = false) ?: continue
				for (target in discovery.findNextSemaphoresVia(dynamicStart, forward)) {
					navigator
						.findAllSwitchConstrainedPaths(dynamicStart, target, DEFAULT_MAX_PATH_DEPTH)
						.filter { it.isNotEmpty() && it.first() == forward }
						.mapNotNullTo(routes) { path -> routeOf(environment, dynamicStart, target, path, sectionName) }
				}
			}
			val sorted = routes.sortedBy { it.key }
			requireDistinctSorted(sorted.map { it.key }, "routes have the key")
			return sorted
		}

		/**
		 * The route of one switch-legal [path] from [start] to [target], or `null` when the path is not
		 * one route: it passes a signal that faces the train or an InOut, or it ends at a signal from
		 * behind.
		 */
		private fun routeOf(
			environment: SimulationEnvironment,
			start: PathSeparator,
			target: PathSeparator,
			path: List<TrackSection>,
			sectionName: Map<DynamicTrackBlock, String>
		): TableRoute? {
			val grid = environment.getRailWayNetGrid()
			val names = mutableListOf<String>()
			val entries = mutableListOf<Point>()
			val switches = mutableMapOf<String, RailSwitch.Conf>()
			var at: PathSeparator = start
			for ((index, section) in path.withIndex()) {
				names += sectionName[section] ?: error("$ERROR section $section is not a graph block")
				entries += grid.getLocation(environment.toDynamic(at)) ?: error("$ERROR $at has no grid location")
				val reached = section.getSecondEnd(at)
				val next = path.getOrNull(index + 1)
				when {
					next == null -> if (!endsFacing(environment, reached, section)) return null
					!passable(environment, reached, section) -> return null
					else ->
						runningPosition(environment, reached, section, next)?.let { (name, conf) ->
							recordRunningPosition(switches, name, conf) { "from ${nameOf(start)} to ${nameOf(target)}" }
						}
				}
				at = reached
			}
			return TableRoute(
				from = nameOf(start),
				to = nameOf(target),
				fromIsInOut = DynamicWrapperUtils.unwrapToStatic(start) is InOut,
				toIsInOut = DynamicWrapperUtils.unwrapToStatic(target) is InOut,
				sections = names,
				entries = entries,
				switches = switches.entries.sortedBy { it.key }.associate { it.key to it.value }
			)
		}

		/** A route ends at an InOut, or at a signal that faces the train arriving over [arrival] (G8). */
		private fun endsFacing(
			environment: SimulationEnvironment,
			reached: PathSeparator,
			arrival: TrackSection
		): Boolean {
			val static = DynamicWrapperUtils.unwrapToStatic(reached)
			return static is InOut ||
				(
					reached is OrientedPathSeparator &&
						semaphoreFacesArrivalVia(environment, environment.toDynamic(reached) as OrientedPathSeparator, arrival) ==
						true
				)
		}

		/** A route passes switches and signals that do not face the train; never an InOut. */
		private fun passable(
			environment: SimulationEnvironment,
			reached: PathSeparator,
			arrival: TrackSection
		): Boolean {
			val static = DynamicWrapperUtils.unwrapToStatic(reached)
			return when {
				static is InOut -> false
				static is RailSwitch -> true
				reached is OrientedPathSeparator ->
					semaphoreFacesArrivalVia(environment, environment.toDynamic(reached) as OrientedPathSeparator, arrival) !=
						true
				else -> true
			}
		}

		/**
		 * The position the route needs at [reached] between [arrival] and [departure], or `null` when
		 * [reached] is not a switch or is wired on two legs only (no position choice).
		 */
		private fun runningPosition(
			environment: SimulationEnvironment,
			reached: PathSeparator,
			arrival: TrackSection,
			departure: TrackSection
		): Pair<String, RailSwitch.Conf>? {
			val switch = DynamicWrapperUtils.unwrapToStatic(reached) as? RailSwitch ?: return null
			val dynamic = environment.toDynamic(reached)
			val location = environment.getRailWayNetGrid().getLocation(dynamic) ?: error("$ERROR $reached has no grid location")
			if (environment.getGraph().assignedEdges(location).size <= TWO_LEGS) return null
			val from = arrivalSegmentAt(environment, dynamic, arrival)
			val to = arrivalSegmentAt(environment, dynamic, departure)
			return switch.getName() to switchPosition(switch, from, to)
		}

		/** The row of the pair ([a], [b]) with [a] before [b] in key order, or `null` when they do not conflict. */
		private fun conflictRow(
			a: TableRoute,
			b: TableRoute,
			lineSections: Set<String>,
			crossingSectionPairs: List<Pair<String, String>>
		): ConflictRow? {
			val entryA = a.entryBySection
			val entryB = b.entryBySection
			val shared = entryA.keys.filter { it in entryB }.sorted()
			val switches =
				a.switches
					.mapNotNull { (name, conf) -> b.switches[name]?.takeIf { it != conf }?.let { "$name:$conf/$it" } }
					.sorted()
			// The candidate list is short, already in (first, second) order and free of duplicates.
			val crossings =
				crossingSectionPairs.filter { (x, y) ->
					(x in entryA && y in entryB) || (x in entryB && y in entryA)
				}
			val types = mutableSetOf<ConflictType>()
			if (shared.isNotEmpty()) types += ConflictType.SHARED_SECTION
			if (switches.isNotEmpty()) types += ConflictType.SWITCH_POSITION
			if (crossings.isNotEmpty()) types += ConflictType.CROSSING
			if (shared.any { entryA.getValue(it) != entryB.getValue(it) }) types += ConflictType.OPPOSING
			if (types.isEmpty()) return null
			return ConflictRow(
				routeA = a.key,
				routeB = b.key,
				types = types,
				sharedSections = shared,
				switches = switches,
				crossings = crossings,
				enforced = types.any { it != ConflictType.CROSSING },
				lineTrack = shared.isNotEmpty() && shared.all { it in lineSections }
			)
		}

		private fun nameOf(separator: PathSeparator): String =
			(DynamicWrapperUtils.unwrapToStatic(separator) as? NodeCell)?.getName()?.takeIf { it.isNotBlank() }
				?: error("$ERROR separator $separator has no name")
	}
}

private const val ERROR = "Conflict table derivation error:"

/**
 * Fail when [sorted] (names in `String` order) holds a name twice; the message names the first
 * duplicate as "two [what] X".
 *
 * @throws IllegalStateException on a duplicate
 */
internal fun requireDistinctSorted(
	sorted: List<String>,
	what: String
) {
	val duplicate = sorted.zipWithNext().firstOrNull { (a, b) -> a == b }?.first
	check(duplicate == null) { "$ERROR two $what $duplicate" }
}

/**
 * The position of [switch] that joins the segments [from] and [to] of its cell.
 *
 * @throws IllegalStateException when a segment is unknown or no position joins the two
 */
internal fun switchPosition(
	switch: RailSwitch,
	from: Cell.Segment?,
	to: Cell.Segment?
): RailSwitch.Conf =
	(if (from != null && to != null) switch.confs[from, to] else null)
		?: error("$ERROR switch ${switch.getName()} joins no position from $from to $to")

/**
 * Record that the route [route] runs over switch [name] in position [conf].
 *
 * @throws IllegalStateException when the route already runs over that switch
 */
internal fun recordRunningPosition(
	switches: MutableMap<String, RailSwitch.Conf>,
	name: String,
	conf: RailSwitch.Conf,
	route: () -> String
) {
	check(name !in switches) { "$ERROR the route ${route()} runs over switch $name twice" }
	switches[name] = conf
}

/**
 * The crossing section pairs (spec #1487 Section 3, rule (c)): pairs of [segments] that properly
 * intersect, each pair and the list in `String` order. Integer orientation test with cross products in
 * `Long`, so JVM and linuxX64 agree.
 *
 * - Segments that share an end cell, or are collinear and disjoint, do not cross.
 * - A collinear overlap is a derivation error.
 * - A segment that passes through one of [nodes] (node cells) it does not end at is a derivation
 *   error; an end cell lying inside another segment is such a case.
 *
 * Segments and nodes are iterated in name and grid order, so the error message is reproducible.
 *
 * @throws IllegalStateException on a derivation error
 */
internal fun findSectionCrossings(
	segments: List<NamedSegment>,
	nodes: Collection<Point>
): List<Pair<String, String>> {
	val sorted = segments.sortedBy { it.name }
	val sortedNodes = nodes.sortedWith(compareBy<Point> { it.x }.thenBy { it.y })
	for (segment in sorted) {
		val inside = sortedNodes.firstOrNull { it != segment.from && it != segment.to && liesOn(segment, it) }
		check(inside == null) {
			"$ERROR track section ${segment.name} passes through the node cell at (${inside?.x},${inside?.y})"
		}
	}
	val crossings = mutableListOf<Pair<String, String>>()
	for (i in sorted.indices) {
		for (j in i + 1 until sorted.size) {
			if (crosses(sorted[i], sorted[j])) crossings += sorted[i].name to sorted[j].name
		}
	}
	return crossings
}

/** Sign of the cross product (b - a) × (c - a): 1, 0 or -1. */
private fun orientation(
	a: Point,
	b: Point,
	c: Point
): Int {
	val cross = (b.x.toLong() - a.x) * (c.y.toLong() - a.y) - (b.y.toLong() - a.y) * (c.x.toLong() - a.x)
	return cross.compareTo(0L)
}

/** Whether [point] lies on [segment] (end cells included). */
private fun liesOn(
	segment: NamedSegment,
	point: Point
): Boolean =
	orientation(segment.from, segment.to, point) == 0 &&
		point.x in minOf(segment.from.x, segment.to.x)..maxOf(segment.from.x, segment.to.x) &&
		point.y in minOf(segment.from.y, segment.to.y)..maxOf(segment.from.y, segment.to.y)

/** Whether [p] and [q] properly cross; throws on a collinear overlap. */
private fun crosses(
	p: NamedSegment,
	q: NamedSegment
): Boolean {
	val o1 = orientation(p.from, p.to, q.from)
	val o2 = orientation(p.from, p.to, q.to)
	val o3 = orientation(q.from, q.to, p.from)
	val o4 = orientation(q.from, q.to, p.to)
	if (o1 == 0 && o2 == 0) {
		check(!overlapsCollinearly(p, q)) { "$ERROR track sections ${p.name} and ${q.name} overlap collinearly" }
		return false
	}
	return o1 != 0 && o2 != 0 && o3 != 0 && o4 != 0 && o1 != o2 && o3 != o4
}

/** Whether collinear [p] and [q] share more than one point. */
private fun overlapsCollinearly(
	p: NamedSegment,
	q: NamedSegment
): Boolean {
	val alongX = p.from.x != p.to.x || q.from.x != q.to.x

	fun coordinate(point: Point): Int = if (alongX) point.x else point.y
	val pLow = minOf(coordinate(p.from), coordinate(p.to))
	val pHigh = maxOf(coordinate(p.from), coordinate(p.to))
	val qLow = minOf(coordinate(q.from), coordinate(q.to))
	val qHigh = maxOf(coordinate(q.from), coordinate(q.to))
	return minOf(pHigh, qHigh) > maxOf(pLow, qLow)
}
