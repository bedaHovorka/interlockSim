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

import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection

/**
 * Pure topology navigation over railway network graph.
 *
 * ## Purpose
 *
 * Provides static graph traversal without any dependency on dynamic state (block reservations,
 * occupancy, etc.). This is the static-topology half of the Path Discovery Restructuring (Issue #292).
 *
 * Every `maxDepth` default in this interface is 100, the value of `DEFAULT_MAX_PATH_DEPTH`.
 *
 * ## Design Principles
 *
 * - **Zero state dependencies**: No calls to `getState()`, `reservedFrom`, or any dynamic state
 * - **Static topology only**: Works with immutable network structure
 * - **Editing context compatible**: Can run in EditingContext (no simulation required)
 * - **Pure graph traversal**: Uses only network topology and switch configuration
 *
 * ## Use Cases
 *
 * 1. **Network validation** - Check connectivity, find dead-ends, detect loops
 * 2. **Editor features** - Highlight possible paths, validate network design
 * 3. **Path planning** - Find all topologically possible routes between points
 * 4. **Foundation for reservation** - [PathReservationService] builds on this for reservation logic
 *
 * ## Separation of Concerns
 *
 * This interface is intentionally separated from:
 * - **Dynamic state** - Block reservations/occupancy (handled by [PathReservationService])
 * - **Train navigation** - Following reserved paths (handled by [TrainNavigationService])
 * - **Simulation execution** - Runtime state management (handled by SimulationContext)
 *
 * ## Thread Safety
 *
 * **NOT thread-safe.** All operations assume single-threaded access to the network graph.
 *
 * @see cz.vutbr.fit.interlockSim.context.Context
 * @see cz.vutbr.fit.interlockSim.context.EditingContext
 * @since Issue #293 (Phase 1 of Issue #292)
 */
interface TopologyNavigator {
	/**
	 * Get the next track section following a path separator, using pure topology traversal.
	 *
	 * This method navigates the railway network graph based only on static topology:
	 * - Current switch positions (static configuration)
	 * - Track block connectivity (graph structure)
	 * - Directional flow through separators
	 *
	 * **Critical: Zero state validation.** This method does NOT check:
	 * - Block reservation status (FREE/RESERVED/OCCUPIED)
	 * - Block ownership (reservedFrom)
	 * - Semaphore states (RED/GREEN)
	 *
	 * ## Navigation Logic
	 *
	 * 1. If `current != null`, try to find next section within the same block
	 * 2. If at block boundary, use graph to find next block via separator
	 * 3. Return first section in next block, or null if no continuation exists
	 *
	 * ## Parameters
	 *
	 * @param separator The path separator (switch, semaphore, InOut) to navigate from
	 * @param current The current track section (for determining direction), or null for initial entry
	 *
	 * ## Return Value
	 *
	 * - **Non-null**: Next track section found in topology
	 * - **Null**: Dead-end, no topological continuation exists
	 *
	 * ## Examples
	 *
	 * ```kotlin
	 * // Navigate from InOut through first block
	 * val firstSection = navigator.getNextTrackSection(inOut, null)
	 *
	 * // Continue through switch
	 * val nextSection = navigator.getNextTrackSection(switch, currentSection)
	 *
	 * // Dead-end at buffer stop
	 * val end = navigator.getNextTrackSection(bufferStop, lastSection) // returns null
	 * ```
	 *
	 * @see findAllTopologicalPaths
	 */
	fun getNextTrackSection(
		separator: PathSeparator,
		current: TrackSection?
	): TrackSection?

	/**
	 * Get the next track block following a node cell, using pure topology traversal.
	 *
	 * This is the low-level graph traversal operation used by [getNextTrackSection].
	 * It queries the railway network graph to find the next block connected to a node cell.
	 *
	 * **Pure graph operation**: Uses only network topology, no state dependencies.
	 *
	 * ## Parameters
	 *
	 * @param nodeCell The node cell (switch, semaphore, InOut) to query
	 * @param current The current track block (for determining direction), or null
	 *
	 * ## Return Value
	 *
	 * - **Non-null**: Next track block found in graph
	 * - **Null**: No following block exists in topology
	 *
	 * ## Note
	 *
	 * This method corresponds to SimulationContext.getNextTrackBlock() but works with
	 * static TrackBlock references instead of DynamicTrackBlock wrappers.
	 */
	fun getNextTrackBlock(
		nodeCell: NodeCell,
		current: TrackBlock?
	): TrackBlock?

	/**
	 * Find all topologically possible paths from start separator to target separator.
	 *
	 * Uses breadth-first search (BFS) to explore all possible routes through the network
	 * graph. Returns multiple paths if switches allow branching.
	 *
	 * **Pure topology**: Ignores all dynamic state (reservations, occupancy, semaphore states).
	 *
	 * ## Algorithm
	 *
	 * 1. BFS exploration from start separator
	 * 2. Follow all possible switch positions
	 * 3. Detect and handle loops (cycle detection)
	 * 4. Stop when target separator is reached
	 *
	 * ## Parameters
	 *
	 * @param start The starting path separator (typically InOut or switch)
	 * @param target The target path separator to reach
	 * @param maxDepth Maximum search depth to prevent infinite loops
	 *
	 * ## Return Value
	 *
	 * List of paths, where each path is a list of track sections in sequence.
	 * - **Empty list**: No topological path exists
	 * - **Single path**: Unique route exists
	 * - **Multiple paths**: Switches allow multiple routes
	 *
	 * ## Examples
	 *
	 * ```kotlin
	 * // Find all routes from entry to exit
	 * val paths = navigator.findAllTopologicalPaths(inOut1, inOut2)
	 * if (paths.isEmpty()) {
	 *     println("No route exists")
	 * } else {
	 *     println("Found ${paths.size} possible route(s)")
	 * }
	 * ```
	 *
	 * ## Use Cases
	 *
	 * - Network validation: Check if route exists between two points
	 * - Editor features: Show all possible routes for user selection
	 * - Not for reservation: [PathReservationService] enumerates its candidates with
	 *   [findAllSwitchConstrainedPaths] (Issue #1385), which never lists a switch-illegal reversal
	 * - Unbounded and uncached: no production code calls it since Issue #1466; every search over the
	 *   topology goes through [findAllSwitchConstrainedPaths] (1B-SP4 D2), and the tripwire
	 *   `SwitchBlindListingCallersTest` lists the callers left (a shared test utility)
	 *
	 * @see getNextTrackSection
	 */
	fun findAllTopologicalPaths(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int = 100
	): List<List<TrackSection>>

	/**
	 * Length of the shortest route from [start] to [target] over the same switch-blind moves as
	 * [findAllTopologicalPaths], or `null` when no route exists.
	 *
	 * The value is `findAllTopologicalPaths(start, target, maxDepth).minOfOrNull { it.sumOf(length) }`, computed
	 * without listing every path; see [DefaultTopologyNavigator.findShortestTopologicalDistance] for where its
	 * search may differ. Listing them grows exponentially with the number of switches: on the Praha fixture
	 * (50 switches) one pair has 912 paths and takes seconds on the JVM and about a minute on linuxX64
	 * (Issue #1148). No default body: the listing one was dead, and an implementation that fell back on it
	 * would run the unbounded listing (Issue #1466).
	 *
	 * @param start    The starting path separator.
	 * @param target   The target path separator to reach.
	 * @param maxDepth Maximum search depth, as in [findAllTopologicalPaths].
	 * @return the shortest route length in meters, or `null` when no route exists
	 * @since Issue #1148
	 */
	fun findShortestTopologicalDistance(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int = 100
	): Double?

	/**
	 * Find all routes from [start] to [target] that respect static switch constraints.
	 *
	 * Same BFS as [findAllTopologicalPaths] but expands each node only through switch
	 * transitions that some switch configuration actually allows (via
	 * `RailSwitch.possibleFollowers`). Physically impossible traversals — e.g. entering a
	 * switch on one branch leg and leaving on the sibling branch leg — are never enumerated.
	 *
	 * Callers deciding **availability** or **reservability** must use this rather than
	 * [findAllTopologicalPaths]: the switch-blind variant admits phantom routes (an all-free
	 * path that reverses through a switch to reach a target's back side while bypassing the
	 * occupied block in front of it), which makes [PathReservationService.isPathAvailable]
	 * return false positives and steers the dispatcher onto blocked tracks (Issue #797
	 * follow-up; same family as Issue #742).
	 *
	 * @param start    The starting path separator.
	 * @param target   The target path separator to reach.
	 * @param maxDepth Maximum search depth to prevent infinite loops.
	 * @return List of switch-legal paths; empty when none exists, and also when the implementation's
	 *   search-node budget is exceeded (Issue #1151, see [DefaultTopologyNavigator.findAllSwitchConstrainedPaths]).
	 * @see findAllTopologicalPaths
	 */
	fun findAllSwitchConstrainedPaths(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int = 100
	): List<List<TrackSection>>
}

/**
 * Public read-only carrier of the internal [RouteSearch]: the visibility workaround for an interface
 * capability, whose member a public implementor could not carry typed by the internal [RouteSearch]
 * (Kotlin forbids `internal` members in an interface and a public member that names an internal type;
 * the precedent is `Train`'s private `EngineHost` adapter and the held-not-implemented
 * [RunEndContentionFlush], Issue #1460 review). Carried by [SwitchConstrainedRouteSearchProvider] and
 * reconstructed into a [RouteSearch] by the `TopologyNavigator.routeSearch` extension, which binds the
 * search's own `(start, target)` pair onto the carrier; [RouteSearch] itself stays internal (owner
 * ruling P11 of PR #1552). Implementation is not offered outside :core.
 *
 * @since Issue #1464 (PR #1552 review round, Copilot thread PRRT_kwDOQyJ9Cc6-alO5)
 */
public sealed interface SwitchConstrainedSearchOutcome {
	/**
	 * The enumeration finished within its node budget. Mirrors [RouteSearch.Completed].
	 *
	 * @property paths every switch-legal route found, in enumeration order; empty when none exists
	 * @property expandedNodes search nodes taken from the queue, the budget-limited quantity
	 */
	public data class Completed(
		val paths: List<List<TrackSection>>,
		val expandedNodes: Int
	) : SwitchConstrainedSearchOutcome

	/**
	 * The enumeration stopped at its node budget. Mirrors [RouteSearch.BudgetExceeded] without the
	 * search's `(start, target)` pair, which the reading extension binds from its own parameters.
	 *
	 * @property nodeBudget the budget that was exhausted
	 * @property expandedNodes nodes expanded before the stop; never more than [nodeBudget]
	 */
	public data class BudgetExceeded(
		val nodeBudget: Int,
		val expandedNodes: Int
	) : SwitchConstrainedSearchOutcome
}

/**
 * The switch-constrained route search a [TopologyNavigator] may additionally carry: the structured
 * outcome of the bounded search, carried as the public [SwitchConstrainedSearchOutcome] because a
 * public implementor can override no member typed by the internal [RouteSearch].
 *
 * Opt-in capability: a navigator that implements it answers the structured search itself, budget
 * semantics included. [DefaultTopologyNavigator] is the production implementor, and a delegating
 * navigator forwards the wrapped one's search by declaration (`TopologyNavigator by real,
 * SwitchConstrainedRouteSearchProvider by real`). A navigator that does not carry it has no budget, and
 * its [TopologyNavigator.findAllSwitchConstrainedPaths] list is the answer -- the documented fallback
 * for test doubles, which never report budget exhaustion.
 *
 * @see SwitchConstrainedSearchOutcome
 * @see DefaultTopologyNavigator.switchConstrainedSearchOutcome
 * @see RouteSearch
 * @since Issue #1464 (PR #1552 review round, Copilot thread PRRT_kwDOQyJ9Cc6-alO5)
 */
internal fun interface SwitchConstrainedRouteSearchProvider {
	/**
	 * The structured outcome of the switch-constrained search behind
	 * [TopologyNavigator.findAllSwitchConstrainedPaths], from the same cache entry for an implementation
	 * that caches one: [SwitchConstrainedSearchOutcome.Completed] with the routes when the enumeration
	 * stayed within its node budget, [SwitchConstrainedSearchOutcome.BudgetExceeded] when it stopped.
	 *
	 * Read by `ReservationTargetDiscovery.probeRoutes` (the fail-fast availability probes) and by
	 * `DefaultPathReservationService.classifyZeroCandidates` after zero candidates.
	 */
	fun switchConstrainedSearchOutcome(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int
	): SwitchConstrainedSearchOutcome
}
