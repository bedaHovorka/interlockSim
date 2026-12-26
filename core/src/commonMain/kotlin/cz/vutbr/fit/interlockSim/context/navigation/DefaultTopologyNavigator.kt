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

import cz.vutbr.fit.interlockSim.context.Context
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.CellUtilities
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.OrientedNodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.emitRunAccountingEvent
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Default implementation of pure topology navigation.
 *
 * ## Architecture
 *
 * This implementation provides static graph traversal logic, separating topology
 * navigation from block state validation (Issue #292).
 *
 * ## Design Principles
 *
 * - **Zero state dependencies**: No calls to DynamicTrackBlock.getState() or reservedFrom
 * - **Static topology only**: Works with immutable network structure from Context
 * - **Pure graph operations**: Uses Context.getGraph() and Context.getRailWayNetGrid()
 * - **No Dynamic wrappers**: Operates on static TrackBlock/NodeCell references only
 *
 * ## Thread Safety
 *
 * **NOT thread-safe.** Assumes single-threaded access to the Context.
 *
 * @property context The railway network context (EditingContext or SimulationContext)
 * @property cacheRoutes Whether switch-constrained route searches are cached per `(start, target, maxDepth)`
 *   (Issue #1151); on by default for a simulation context, whose topology never changes, never for an
 *   editing context
 * @property routeNodeBudget Most search nodes one switch-constrained route enumeration expands before it
 *   gives up and [findAllSwitchConstrainedPaths] answers an empty list (Issue #1151); defaults to
 *   [ROUTE_SEARCH_NODE_BUDGET]
 * @since Issue #293 (Phase 1 of Issue #292)
 */
class DefaultTopologyNavigator(
	private val context: Context<Cell, out TrackBlock>,
	private val cacheRoutes: Boolean = context is SimulationContext,
	private val routeNodeBudget: Int = ROUTE_SEARCH_NODE_BUDGET
) : TopologyNavigator,
	SwitchConstrainedRouteSearchProvider {
	companion object {
		/**
		 * Default node budget of one switch-constrained route enumeration (Issue #1151): the most
		 * search nodes [searchSwitchConstrainedPaths] takes from its queue before it gives up with
		 * [RouteSearch.BudgetExceeded].
		 *
		 * Measured basis (JVM, 2026-10-11, depth cap 100). The BFS is cut at the target, so the
		 * count depends on the target too; for InOut targets it depends on the start only, because
		 * InOuts are dead ends and nothing behind them can be pruned. Mid-network targets (for
		 * example semaphores behind `isPathAvailable`) prune their subtree at the target, so their
		 * counts are smaller.
		 * - Shipped networks: the largest enumeration of any ordered InOut pair expands 236 nodes on
		 *   `praha-hlavni-nadrazi.xml` (50 switches, about 2.5 ms), 47 on `cerveny_ujezd.xml` and 13
		 *   on `vyhybna.xml`.
		 * - Largest enumeration the test suite requires: the synthetic 15-stage
		 *   `TestTopologies.branchySwitchChain` (32,768 routes) expands 229,371 nodes; the
		 *   `DefaultAutomaticPathFindingServiceTest` performance contract needs it to complete.
		 *
		 * 300,000 keeps that contract with about 30 % headroom, is more than 1,000 times the Praha
		 * maximum, and stops a 16-stage chain (458,747 nodes) or anything larger with
		 * [RouteSearch.BudgetExceeded] after seconds of search, once per `(start, target, maxDepth)`
		 * cache key (the expansion depends on the start only, the key also on the target), instead of
		 * letting it grow without bound.
		 * `RouteSearchBudgetTest.everyFixtureInOutPairCompletesWithinTheDefaultBudget` is the
		 * tripwire that fails when a shipped fixture outgrows it.
		 */
		internal const val ROUTE_SEARCH_NODE_BUDGET: Int = 300_000
	}

	/**
	 * Switch-constrained route searches of this navigator, keyed on `(start, target, maxDepth)`
	 * (Issue #1151). Used only when [cacheRoutes] is set, that is for a simulation context, whose
	 * topology never changes; an editing context changes its topology in place and is never cached.
	 * The entries hold topology only: which blocks a route crosses, never whether they are free.
	 * A plain map, confined to the simulation thread like the rest of the simulation state; the
	 * editor (including the path preview) uses an editing context, whose navigator never caches.
	 */
	private val routeCache = mutableMapOf<RouteKey, RouteSearch>()

	/** Switch-constrained enumerations this navigator has run, cached or not (diagnostics). */
	internal var routeEnumerationCount: Int = 0
		private set

	/** Number of `(start, target, maxDepth)` searches held in the route cache (diagnostics). */
	internal val routeCacheSize: Int
		get() = routeCache.size

	/**
	 * Get the next track section following a path separator, using pure topology traversal.
	 *
	 * This implementation provides static topology navigation without state validation (Issue #292).
	 *
	 * ## Navigation Logic
	 *
	 * 1. If current != null, search within same block for next section
	 * 2. At block boundary, extract static NodeCell from separator
	 * 3. Query graph for next track block via getNextTrackBlock
	 * 4. Return first section in next block
	 *
	 * ## Critical Difference from Simulation Version
	 *
	 * **Not done here** (compared with a state-aware version):
	 * - Block state validation (FREE/RESERVED/OCCUPIED)
	 * - Reservation ownership checks (reservedFrom comparison)
	 * - Navigation blocking for unreserved blocks
	 *
	 * This method provides ONLY topological navigation. State-aware navigation
	 * is handled by PathReservationService and TrainNavigationService.
	 */
	override fun getNextTrackSection(
		separator: PathSeparator,
		current: TrackSection?
	): TrackSection? {
		// Step 1: Try to find next section within same block (if current != null)
		// Kotlin idiom: Use let for cleaner null-safe chaining
		current?.let {
			val block = it.getTrackBlock()
			block.getNextTrackSection(separator, it)?.also { nextSection ->
				logger.trace { "getNextTrackSection: found next section within same block from $separator" }
				return nextSection
			}
		}

		// Step 2: At block boundary - navigate to next block via graph
		// Extract static NodeCell for graph operations (handles both static NodeCell and Dynamic* wrappers)
		val staticNodeCell = CellUtilities.assertNodeCell(separator)

		// Convert PathSeparator to NodeCell for getNextTrackBlock call
		// Kotlin idiom: Use as? for safe cast with elvis operator
		val nodeCell = (separator as? NodeCell) ?: staticNodeCell

		// Step 3: Query graph for next block and return first section
		val result = getNextTrackBlock(nodeCell, current?.getTrackBlock())?.getNextTrackSection(separator, null)
		logger.trace {
			"getNextTrackSection: navigating network from $separator, result: ${if (result != null) "found" else "not found"}"
		}
		return result
	}

	/**
	 * Get the next track block following a node cell, using pure topology traversal.
	 *
	 * This implementation corresponds to DefaultSimulationContext.getNextTrackBlock(),
	 * but operates on static TrackBlock references instead of
	 * DynamicTrackBlock wrappers.
	 *
	 * ## Graph Query Logic (Extracted from DefaultSimulationContext)
	 *
	 * 1. Extract static NodeCell from input (handles Dynamic* wrappers)
	 * 2. Get location (Point) of the NodeCell in grid
	 * 3. Determine segment based on current block direction
	 * 4. Get following segment using NodeCell navigation methods
	 * 5. Query graph for edge assigned to following segment
	 *
	 * ## Direction Handling
	 *
	 * **When segment==null** (no known incoming direction):
	 * - Considers all possible exit directions via `joins()`
	 * - Selects a single next block (e.g. first matching candidate) in a deterministic way
	 * - Expected at entry points where direction cannot be determined from context
	 *
	 * **When segment!=null** (known incoming direction):
	 * - Queries node's `getFollowingSegment()` for deterministic exit
	 * - OrientedNodeCell returns single exit (requires non-null result)
	 * - Non-oriented cells (switches) may return multiple branches, but this method
	 *   returns only one chosen next block
	 *
	 * ## Critical Difference from Simulation Version
	 *
	 * - Returns static `TrackBlock` instead of `DynamicTrackBlock`
	 * - No dynamic wrapper lookups or state dependencies
	 * - Pure topology navigation without reservation state
	 */
	override fun getNextTrackBlock(
		nodeCell: NodeCell,
		current: TrackBlock?
	): TrackBlock? {
		// Extract static NodeCell if it's a Dynamic wrapper
		// (Extracted from DefaultSimulationContext.getNextTrackBlock)
		val staticNodeCell = CellUtilities.assertNodeCell(nodeCell)

		// Get location and segment
		val location = context.getRailWayNetGrid().getLocation(staticNodeCell) ?: return null
		val segment = getSegment(location, current)

		// Determine following segment based on NodeCell type
		// Kotlin idiom: Use when expression with smart casts
		// NOTE: Uses same logic as getAllNextTrackBlocks() for consistency (Issue #291)
		// Performance optimization: Return segment directly for oriented cells (avoids Set allocation)
		val followingSegment: Cell.Segment? =
			when (staticNodeCell) {
				is OrientedNodeCell -> {
					// Oriented cells have single deterministic direction
					when {
						segment == null -> {
							// No incoming direction known
							// SPECIAL CASE: InOut connects bidirectionally at direction()
							// Track connection is at direction() for both entry and exit
							when (staticNodeCell) {
								is InOut -> staticNodeCell.getTrackConnectionDirection()
								else -> staticNodeCell.joins().firstOrNull()
							}
						}

						else -> {
							// Known incoming direction - get deterministic exit
							// May return null at dead ends (e.g., InOut exit points)
							staticNodeCell.getFollowingSegment(segment)
						}
					}
				}

				else -> {
					// Non-oriented (switches) may have multiple branches
					// For topology navigation, return ALL possible exit segments regardless of switch configuration
					// (possibleFollowers() would only return configuration-dependent paths)
					val allJoins = staticNodeCell.joins()
					val followingSegments =
						if (segment != null) {
							// Exclude the incoming segment to avoid going backwards
							allJoins - segment
						} else {
							// No incoming segment (starting point), explore all directions
							allJoins
						}
					// Get first valid segment with forward-direction preference
					// (maintains single-path navigation semantics)
					preferForwardSegment(staticNodeCell, segment, followingSegments)
				}
			} ?: return null

		// Query graph for edge assigned to following segment
		return context.getGraph().assignedEdges(location)[followingSegment]
	}

	/**
	 * Select the most appropriate following segment at a switch, preferring segments
	 * that continue in the same spatial direction through the switch.
	 *
	 * For HORIZONTAL switches: prefers segments on the opposite side to continue
	 * traveling through the switch in the same overall direction.
	 *
	 * Falls back to sorted() for determinism when direction cannot be determined.
	 *
	 * ## Switch Traversal Logic
	 *
	 * When traveling through a switch, you ENTER from one side and EXIT from the OPPOSITE side:
	 * - Traveling RIGHT: enter via LEFT segment (dx < 0), exit via RIGHT segment (dx > 0)
	 * - Traveling LEFT: enter via RIGHT segment (dx > 0), exit via LEFT segment (dx < 0)
	 *
	 * This is because segment dx values indicate direction FROM cell center:
	 * - Segment A (dx=-1): on LEFT side of cell
	 * - Segment F (dx=+1): on RIGHT side of cell
	 *
	 * ## Algorithm
	 *
	 * 1. If HORIZONTAL spatial type and incoming segment known:
	 *    - Filter candidates with OPPOSITE dx sign from incoming
	 *    - Return first from sorted filtered list (deterministic)
	 * 2. Otherwise: return first from sorted candidates (deterministic fallback)
	 *
	 * ## Example
	 *
	 * From doB2 (X=24) → vB (X=26) traveling RIGHT:
	 * - Entered vB via segment with dx < 0 (from LEFT side)
	 * - Candidates at vB: {A (dx=-1, toward doB1), F (dx=+1, toward zB)}
	 * - Filter: candidates with dx > 0 (opposite sign) → {F}
	 * - Result: F (exits RIGHT side, continues to zB at X=27)
	 *
	 * ## Why Opposite Signs?
	 *
	 * To continue traveling in the same overall direction (e.g., RIGHT), you must:
	 * 1. Enter switch from the LEFT (incoming segment dx < 0)
	 * 2. Exit switch to the RIGHT (outgoing segment dx > 0)
	 *
	 * This prevents routing back toward the direction you came from.
	 *
	 * @param nodeCell The switch node cell
	 * @param incoming The incoming segment (null if starting at this node)
	 * @param candidates Set of possible outgoing segments
	 * @return The selected segment, or null if no candidates
	 */
	private fun preferForwardSegment(
		nodeCell: NodeCell,
		incoming: Cell.Segment?,
		candidates: Set<Cell.Segment>
	): Cell.Segment? {
		if (candidates.isEmpty()) return null

		// If HORIZONTAL spatial type and incoming segment is known
		if (nodeCell.getSpatialType() == Cell.SpatialType.HORIZONTAL && incoming != null) {
			val incomingDx = incoming.dx

			// Filter candidates with OPPOSITE dx sign (continue forward through switch)
			// When traveling through a switch, you enter from one side and exit from opposite side
			// Incoming dx=-1 (entered from LEFT) → exit dx=+1 (continue RIGHT)
			// Incoming dx=+1 (entered from RIGHT) → exit dx=-1 (continue LEFT)
			// Note: dx * incomingDx < 0 means opposite signs
			val forward =
				candidates.filter { candidate ->
					candidate.dx * incomingDx < 0
				}

			if (forward.isNotEmpty()) {
				// Return first from sorted for determinism
				return forward.sorted().first()
			}
		}

		// Fallback: use sorted for determinism when no directional preference
		return candidates.sorted().firstOrNull()
	}

	/**
	 * Find all topologically possible paths from start separator to target separator.
	 *
	 * Uses breadth-first search (BFS) to explore all possible routes through the network
	 * graph. Handles loops via cycle detection (visited set).
	 *
	 * ## Algorithm
	 *
	 * 1. Initialize BFS queue with start separator
	 * 2. For each separator, explore all possible next sections
	 * 3. Track visited separators to detect cycles
	 * 4. Build path by following parent pointers
	 * 5. Stop when target separator is reached
	 *
	 * ## Cycle Detection
	 *
	 * Railway networks can contain loops (e.g., around-the-block routing).
	 * The algorithm uses **per-path ancestor-chain cycle detection** instead of a global visited set.
	 * This allows the same separator to be visited via different paths (needed for enumerating ALL paths),
	 * while preventing infinite loops within a single path.
	 *
	 * ## Dynamic Wrapper Handling
	 *
	 * This method supports both static PathSeparators and Dynamic wrappers.
	 * Equality comparison uses the static reference for consistent behavior across
	 * EditingContext (static) and SimulationContext (dynamic) environments.
	 *
	 * ## Performance Characteristics
	 *
	 * - **Time complexity**: O(k * (V + E)) where k = number of paths, V = separators, E = connections
	 * - **Space complexity**: O(k * V) for storing k paths of average length V, plus O(maxDepth) for BFS queue
	 * - **Best case**: O(1) when start == target
	 * - **Worst case**: Bounded by maxDepth to prevent runaway exploration
	 * - **Note**: Can revisit separators via different branches (enumerates all paths, not single path)
	 *
	 * @param start The starting path separator
	 * @param target The target path separator to reach
	 * @param maxDepth Maximum search depth to prevent runaway exploration
	 * @return List of paths (each path is a list of track sections)
	 */
	override fun findAllTopologicalPaths(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int
	): List<List<TrackSection>> =
		searchPaths(start, target, maxDepth, nodeBudget = Int.MAX_VALUE) { separator, section ->
			getAllNextTrackSections(separator, section)
		}.paths

	/**
	 * Dijkstra search over the moves of [getAllNextTrackSections], so the result matches the
	 * minimum route length of [findAllTopologicalPaths] without listing every path.
	 *
	 * A search state is the separator plus the section that led into it, because the next moves
	 * depend on the travel direction. States are normalized to static cells and blocks, so static
	 * and dynamic contexts give the same result. A state is expanded, or accepted as the target,
	 * only while its depth is below [maxDepth], checked in the same order as the path listing.
	 *
	 * The search itself is [boundedShortestDistance]: its depth bound is exact. The one difference from the
	 * listing is that the search does not forbid a route from passing one separator twice. On all
	 * 174 InOut pairs of the test fixtures and `vyhybna.xml` both give the same value at the
	 * default depth (Issue #1148).
	 */
	override fun findShortestTopologicalDistance(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int
	): Double? =
		boundedShortestDistance(
			start = DistanceState(start, null),
			isTarget = { CellUtilities.isSameSeparator(it.separator, target) },
			maxDepth = maxDepth,
			key = DistanceState::key
		) { state ->
			getAllNextTrackSections(state.separator, state.section).map { section ->
				DistanceState(section.getSecondEnd(state.separator), section) to section.length()
			}
		}

	/** Search state of [findShortestTopologicalDistance]: a separator and the section that led into it. */
	private class DistanceState(
		val separator: PathSeparator,
		val section: TrackSection?
	) {
		/** Identity of the state, normalized to the static cell and the static block. */
		fun key(): Pair<NodeCell, Any?> =
			CellUtilities.assertNodeCell(separator) to section?.let { (it as? DynamicTrackBlock)?.staticRef ?: it }
	}

	/**
	 * Helper method to get segment for a location based on current block direction.
	 *
	 * Extracted from DefaultSimulationContext to support getNextTrackBlock.
	 * This method determines which segment of the NodeCell to use based on the
	 * direction we're coming from (current block).
	 *
	 * @param location The location (Point) of the NodeCell in the grid
	 * @param current The current track block (for determining direction), or null
	 * @return The segment to use for navigation, or null if none found
	 */
	private fun getSegment(
		location: cz.vutbr.fit.interlockSim.util.Point,
		current: TrackBlock?
	): Cell.Segment? {
		current ?: return null

		// Query graph for all edges assigned to this location
		val assignedEdges = context.getGraph().assignedEdges(location)

		// Find the segment that connects to the current block. In a simulation context the graph
		// edges are DynamicTrackBlock wrappers while `current` has already been normalized to its
		// static ref by staticTrackBlock(); compare on the static ref of both sides so the switch
		// constraint is not silently a no-op in simulation contexts (Issue #797 follow-up).
		val currentStatic = staticRefOf(current)
		for (segment in assignedEdges.keys) {
			if (staticRefOf(assignedEdges[segment]) == currentStatic) {
				return segment
			}
		}
		return null
	}

	/** Normalize a [TrackBlock] (possibly a [DynamicTrackBlock] wrapper) to its static ref. */
	private fun staticRefOf(block: TrackBlock?): TrackBlock? = (block as? DynamicTrackBlock)?.staticRef ?: block

	/**
	 * Get the next track sections following a path separator while respecting static
	 * switch constraints encoded in the graph.
	 *
	 * This is similar to [getAllNextTrackSections], but at a [RailSwitch] it filters
	 * outgoing track blocks to those reachable from the incoming segment according to
	 * [RailSwitch.possibleFollowers]. This prevents invalid transitions such as passing
	 * straight through a switch from the diverging end to the branch end.
	 *
	 * @param separator The separator to navigate from
	 * @param current The current track section (for determining incoming direction), or null
	 * @return List of valid next track sections (may be empty, or contain multiple for switches)
	 */
	internal fun getSwitchConstrainedNextTrackSections(
		separator: PathSeparator,
		current: TrackSection?
	): List<TrackSection> {
		val candidates = getAllNextTrackSections(separator, current)
		val staticSwitch = CellUtilities.assertNodeCell(separator) as? RailSwitch ?: return candidates
		val staticCurrent = staticTrackBlock(current) ?: return candidates

		val location = context.getRailWayNetGrid().getLocation(staticSwitch) ?: return candidates
		val incomingSegment = getSegment(location, staticCurrent) ?: return candidates
		val allowed = staticSwitch.possibleFollowers(incomingSegment)

		return candidates.filter { candidate ->
			val staticCandidate = staticTrackBlock(candidate) ?: return@filter false
			if (staticCandidate === staticCurrent) return@filter true
			val outgoingSegment = getSegment(location, staticCandidate) ?: return@filter false
			allowed.contains(outgoingSegment)
		}
	}

	/**
	 * Find all topologically valid routes from start to target that respect static
	 * switch constraints encoded in the graph.
	 *
	 * Uses the same BFS as [findAllTopologicalPaths] but expands each node with
	 * [getSwitchConstrainedNextTrackSections] so that invalid switch transitions are
	 * never included in the returned routes.
	 *
	 * Bounded and cached (Issue #1151): the enumeration stops after the navigator's node budget
	 * ([ROUTE_SEARCH_NODE_BUDGET] by default) and then answers an empty list, as for a pair without
	 * a route ([searchSwitchConstrainedPaths] gives the structured [RouteSearch.BudgetExceeded]).
	 * In a simulation context every `(start, target, maxDepth)` search runs once per navigator and
	 * later calls return the same list.
	 *
	 * What the empty list means to callers over budget: `reservePath` reads the structured outcome
	 * ([routeSearch]) after zero candidates and reports `RouteSearchInconclusive` (Issue #1464) -- a
	 * permanent refusal every consumer treats as `NoPathExists` (`InOutWorker` throws, `MultiTrainLoop`
	 * records `NO_ROUTE`), with its own denial code `ROUTE_SEARCH_INCONCLUSIVE`. The availability probes
	 * `isPathAvailable` and `isPathToAnyNextSemaphoreAvailable` do not read this list: they read
	 * [switchConstrainedRouteSearch] and throw on an over-budget search (Issue #1466), where they used
	 * to read it as "every path blocked" and let a train wait forever behind the one budget warning.
	 * No shipped network gets near the budget (at most 236 expanded nodes against
	 * [ROUTE_SEARCH_NODE_BUDGET]).
	 */
	override fun findAllSwitchConstrainedPaths(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int
	): List<List<TrackSection>> =
		when (val search = switchConstrainedRouteSearch(start, target, maxDepth)) {
			is RouteSearch.Completed -> search.paths
			is RouteSearch.BudgetExceeded -> emptyList()
		}

	/**
	 * The structured outcome behind [findAllSwitchConstrainedPaths]: the same search with this
	 * navigator's budget ([routeNodeBudget]), from the same cache entry, but an over-budget search
	 * stays a [RouteSearch.BudgetExceeded] instead of becoming an empty list (Issue #1466). Read by the
	 * availability probes of [ReservationTargetDiscovery], which fail fast on it.
	 */
	internal fun switchConstrainedRouteSearch(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int
	): RouteSearch {
		val freshSearch = { searchSwitchConstrainedPaths(start, target, maxDepth, routeNodeBudget) }
		return if (cacheRoutes) {
			routeCache.getOrPut(RouteKey(start, target, maxDepth), freshSearch)
		} else {
			freshSearch()
		}
	}

	/**
	 * The [SwitchConstrainedRouteSearchProvider] view of [switchConstrainedRouteSearch]: the structured
	 * search typed by the public [SwitchConstrainedSearchOutcome] carrier, since an override typed by the
	 * internal [RouteSearch] cannot live on a public class. Delegates to the same member -- the same
	 * cache entry, the same budget, no extra enumeration -- and maps it one-to-one into the carrier.
	 */
	override fun switchConstrainedSearchOutcome(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int
	): SwitchConstrainedSearchOutcome =
		when (val search = switchConstrainedRouteSearch(start, target, maxDepth)) {
			is RouteSearch.Completed -> {
				SwitchConstrainedSearchOutcome.Completed(search.paths, search.expandedNodes)
			}

			is RouteSearch.BudgetExceeded -> {
				SwitchConstrainedSearchOutcome.BudgetExceeded(search.nodeBudget, search.expandedNodes)
			}
		}

	/**
	 * Enumerate the switch-legal routes from [start] to [target], like
	 * [findAllSwitchConstrainedPaths], but stop after [nodeBudget] expanded search nodes and say so
	 * with [RouteSearch.BudgetExceeded] (Issue #1151). Never cached.
	 *
	 * Within the budget the routes and their order are exactly those of the unbounded enumeration.
	 * A stop is logged once at WARN and announced as [RunAccountingEvent.RouteSearchBudgetExceeded]
	 * (Issue #1306), which the run's performance row counts.
	 */
	internal fun searchSwitchConstrainedPaths(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int,
		nodeBudget: Int
	): RouteSearch {
		routeEnumerationCount++
		val outcome =
			searchPaths(start, target, maxDepth, nodeBudget) { separator, section ->
				getSwitchConstrainedNextTrackSections(separator, section)
			}
		if (!outcome.budgetExceeded) {
			// The BFS list is the cache's outgoing answer: it must be private to the entry, or one
			// future sorting consumer would corrupt every later answer.
			return RouteSearch.Completed(outcome.paths.toList(), outcome.expandedNodes)
		}
		logger.warn {
			"Route search from $start to $target stopped after ${outcome.expandedNodes} expanded nodes " +
				"(budget $nodeBudget); there is no answer about the pair, callers decide"
		}
		// Issue #1306 (Goal 6 SP8): counted in the run's performance row; a no-op outside a run.
		emitRunAccountingEvent(
			RunAccountingEvent.RouteSearchBudgetExceeded(
				start = start.toString(),
				target = target.toString(),
				nodeBudget = nodeBudget,
				expandedNodes = outcome.expandedNodes,
				time = currentSimulationTime()
			)
		)
		return RouteSearch.BudgetExceeded(start, target, nodeBudget, outcome.expandedNodes)
	}

	/**
	 * Shared BFS engine behind [findAllTopologicalPaths] and [findAllSwitchConstrainedPaths];
	 * the two methods differ only in the [nextSectionsOf] expansion (plain graph walk versus
	 * switch-rule filtering).
	 *
	 * Enumerates every route from [start] to [target], up to [maxDepth]. Cycle detection is
	 * per-path (ancestor chain) instead of a global visited set. This allows the same separator
	 * to be visited via different paths (needed for enumerating ALL paths), while preventing
	 * infinite loops within a single path.
	 *
	 * @param start The starting path separator
	 * @param target The target path separator to reach
	 * @param maxDepth Maximum search depth to prevent runaway exploration
	 * @param nodeBudget Most nodes taken from the queue; the search stops with
	 *   [PathSearchOutcome.budgetExceeded] set when more remain (Issue #1151)
	 * @param nextSectionsOf Supplies the next track sections from a separator, respecting the
	 *   caller's transition rules
	 * @return the paths found (each path is a list of track sections) and the search size
	 * @since issue #1123 review round -- the two near-identical BFS bodies were the Sonar
	 *   new-code duplication flagged on PR #1138
	 */
	private fun searchPaths(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int,
		nodeBudget: Int,
		nextSectionsOf: (separator: PathSeparator, current: TrackSection?) -> List<TrackSection>
	): PathSearchOutcome {
		val paths = mutableListOf<List<TrackSection>>()
		val queue = ArrayDeque<PathNode>()
		var expandedNodes = 0

		// Initialize BFS with start separator
		queue.add(PathNode(start, null, null))

		while (queue.isNotEmpty()) {
			if (expandedNodes >= nodeBudget) {
				return PathSearchOutcome(paths, expandedNodes, budgetExceeded = true)
			}
			expandedNodes++
			val node = queue.removeFirst()
			val separator = node.separator

			// Check depth limit
			if (node.depth >= maxDepth) {
				continue
			}

			// Cycle detection: Check if separator appears in this path's ancestor chain
			// This allows reaching the same separator via different paths (needed for finding ALL paths)
			if (isInAncestorChain(separator, node.parent)) {
				continue
			}

			// Check if we reached the target
			// Note: CellUtilities.isSameSeparator handles static separators and dynamic wrappers in any combination
			if (CellUtilities.isSameSeparator(separator, target)) {
				paths.add(buildPath(node))
				continue
			}

			// Explore all possible next sections from this separator
			// For switches, this may return multiple branches
			val nextSections = nextSectionsOf(separator, node.section)
			for (nextSection in nextSections) {
				// Get the separator at the end of this section
				val nextSeparator = nextSection.getSecondEnd(separator)
				queue.add(PathNode(nextSeparator, nextSection, node))
			}
		}

		return PathSearchOutcome(paths, expandedNodes, budgetExceeded = false)
	}

	/** Result of [searchPaths]: the paths found, the nodes expanded, and whether the budget ran out. */
	private class PathSearchOutcome(
		val paths: List<List<TrackSection>>,
		val expandedNodes: Int,
		val budgetExceeded: Boolean
	)

	/**
	 * Key of [routeCache]. Separators are compared by identity: a dynamic wrapper equals its static
	 * cell one way only, and the two give routes made of different section objects.
	 */
	private class RouteKey(
		val start: PathSeparator,
		val target: PathSeparator,
		val maxDepth: Int
	) {
		override fun equals(other: Any?): Boolean =
			other is RouteKey && start === other.start && target === other.target && maxDepth == other.maxDepth

		override fun hashCode(): Int = (start.hashCode() * 31 + target.hashCode()) * 31 + maxDepth
	}

	/**
	 * Get all possible next track sections following a path separator.
	 *
	 * This method is similar to getNextTrackSection, but explores ALL possible branches
	 * at switches instead of just the first one. This is essential for findAllTopologicalPaths
	 * to discover all possible routes through the network.
	 *
	 * @param separator The separator to navigate from
	 * @param current The current track section (for within-block navigation), or null
	 * @return List of all possible next track sections (may be empty, or contain multiple for switches)
	 */
	internal fun getAllNextTrackSections(
		separator: PathSeparator,
		current: TrackSection?
	): List<TrackSection> {
		// Step 1: Try within-block navigation first
		current?.let {
			val block = it.getTrackBlock()
			block.getNextTrackSection(separator, it)?.let { nextSection ->
				// Found next section within same block
				return listOf(nextSection)
			}
		}

		// Step 2: At block boundary - explore ALL possible next blocks
		val staticNodeCell = CellUtilities.assertNodeCell(separator)
		val nodeCell = (separator as? NodeCell) ?: staticNodeCell

		// Get all possible next blocks
		val nextBlocks = getAllNextTrackBlocks(nodeCell, current?.getTrackBlock())

		// Map each block to its first section from this separator
		return nextBlocks.mapNotNull { block ->
			block.getNextTrackSection(separator, null)
		}
	}

	/**
	 * Get all possible next track blocks following a node cell (recursive helper).
	 *
	 * For oriented cells (InOut, Semaphore), returns single deterministic block.
	 * For switches (RailSwitch), returns ALL possible blocks for all branches.
	 *
	 * ## Direction Handling
	 *
	 * **When segment==null** (no known incoming direction):
	 * - Explores ALL possible exit directions via `joins()`
	 * - Expected at entry points or when exploring all paths
	 *
	 * **When segment!=null** (known incoming direction):
	 * - Queries node's navigation methods for valid exits
	 * - OrientedNodeCell: single deterministic direction (requires non-null result)
	 * - Non-oriented cells: multiple branches possible
	 *
	 * @param nodeCell The node cell to navigate from
	 * @param current The current track block (for determining direction), or null
	 * @return List of all possible next track blocks (may be empty, or contain multiple for switches)
	 */
	private fun getAllNextTrackBlocks(
		nodeCell: NodeCell,
		current: TrackBlock?
	): List<TrackBlock> {
		val staticNodeCell = CellUtilities.assertNodeCell(nodeCell)
		val location = context.getRailWayNetGrid().getLocation(staticNodeCell) ?: return emptyList()
		val segment = getSegment(location, current)

		// Determine ALL following segments based on NodeCell type
		val followingSegments: Set<Cell.Segment> =
			when (staticNodeCell) {
				is OrientedNodeCell -> {
					// Oriented cells have single deterministic direction
					when {
						segment == null -> {
							// No incoming direction - explore all possible exits
							// Avoids IllegalStateException from getFollowingSegment(null)
							staticNodeCell.joins()
						}

						else -> {
							// Known incoming direction - find deterministic exit
							// May return null at dead ends (e.g., InOut exit points)
							val following = staticNodeCell.getFollowingSegment(segment)
							if (following != null) setOf(following) else emptySet()
						}
					}
				}

				else -> {
					// Non-oriented (switches) may have multiple branches
					// For topology navigation, return ALL possible exit segments regardless of switch configuration
					// (possibleFollowers() would only return configuration-dependent paths)
					val allJoins = staticNodeCell.joins()
					if (segment != null) {
						// Exclude the incoming segment to avoid going backwards
						allJoins - segment
					} else {
						// No incoming segment (starting point), explore all directions
						allJoins
					}
				}
			}

		// Query graph for ALL edges assigned to following segments
		val assignedEdges = context.getGraph().assignedEdges(location)
		return followingSegments.mapNotNull { followingSegment ->
			assignedEdges[followingSegment]
		}
	}

	/**
	 * Return the static [TrackBlock] behind a [TrackSection], handling dynamic wrappers.
	 *
	 * This normalizes both static sections and [cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock]
	 * wrappers to the same identity so that graph segment lookups and block comparisons work
	 * regardless of whether the service is used in an editing or simulation context.
	 */
	private fun staticTrackBlock(section: TrackSection?): TrackBlock? {
		section ?: return null
		return (section as? DynamicTrackBlock)?.staticRef ?: section as? TrackBlock
	}

	/**
	 * Check if a separator appears in the ancestor chain of a node (cycle detection).
	 *
	 * This method traverses the parent chain to detect if we're revisiting a separator
	 * within the SAME path (which would create a cycle). This is different from the
	 * previous global visited set, which prevented visiting a separator via ANY path.
	 *
	 * For finding ALL topological paths, we need to allow reaching the same separator
	 * via different paths (e.g., switch with MAIN and BRANCH), but prevent cycles within
	 * a single path.
	 *
	 * @param separator The separator to check for
	 * @param parentNode The parent node to start checking from (may be null for root)
	 * @return true if separator appears in the ancestor chain, false otherwise
	 */
	private fun isInAncestorChain(
		separator: PathSeparator,
		parentNode: PathNode?
	): Boolean {
		var current = parentNode
		while (current != null) {
			if (CellUtilities.isSameSeparator(separator, current.separator)) {
				return true
			}
			current = current.parent
		}
		return false
	}

	/**
	 * Build path by following parent pointers from target node back to start.
	 *
	 * Kotlin idiom: Use generateSequence to traverse parent chain, then reverse for forward order.
	 *
	 * @param targetNode The final node in the path (where we reached the target separator)
	 * @return List of track sections in forward order (start to target)
	 */
	private fun buildPath(targetNode: PathNode): List<TrackSection> =
		generateSequence(targetNode) { it.parent }
			.mapNotNull { it.section }
			.toList()
			.reversed()

	/**
	 * Internal node for BFS path exploration.
	 *
	 * @property separator The path separator at this node
	 * @property section The track section that led to this node (null for start)
	 * @property parent The parent node (null for start)
	 */
	private data class PathNode(
		val separator: PathSeparator,
		val section: TrackSection?,
		val parent: PathNode?
	) {
		val depth: Int = if (parent == null) 0 else parent.depth + 1
	}
}

/**
 * The structured switch-constrained route search of any [TopologyNavigator] (Issue #1464), read by
 * `ReservationTargetDiscovery.probeRoutes` and by `DefaultPathReservationService.classifyZeroCandidates`
 * after zero candidates.
 *
 * Provider-first: a navigator that carries [SwitchConstrainedRouteSearchProvider] answers from its own
 * structured search -- for a [DefaultTopologyNavigator] the same cache entry as
 * [TopologyNavigator.findAllSwitchConstrainedPaths], so it never searches twice in a simulation context,
 * and a delegating navigator forwards the wrapped one's budget by implementing the provider
 * (`TopologyNavigator by real, SwitchConstrainedRouteSearchProvider by real`). A navigator that does not
 * carry the provider (a test double) has no budget, so its
 * [TopologyNavigator.findAllSwitchConstrainedPaths] list is the answer, wrapped as [RouteSearch.Completed]
 * -- the documented fallback, whose limitation is that such a navigator never reports budget exhaustion:
 * opting in through the provider is how a wrapped navigator keeps the budgeted semantics.
 *
 * A top-level extension because an interface member cannot be `internal`; [RouteSearch] stays internal,
 * typed by the carrier behind [SwitchConstrainedSearchOutcome].
 */
internal fun TopologyNavigator.routeSearch(
	start: PathSeparator,
	target: PathSeparator,
	maxDepth: Int
): RouteSearch {
	val outcome =
		(this as? SwitchConstrainedRouteSearchProvider)?.switchConstrainedSearchOutcome(start, target, maxDepth)
	return when (outcome) {
		null -> {
			RouteSearch.Completed(findAllSwitchConstrainedPaths(start, target, maxDepth), expandedNodes = 0)
		}

		is SwitchConstrainedSearchOutcome.Completed -> {
			RouteSearch.Completed(outcome.paths, outcome.expandedNodes)
		}

		is SwitchConstrainedSearchOutcome.BudgetExceeded -> {
			RouteSearch.BudgetExceeded(start, target, outcome.nodeBudget, outcome.expandedNodes)
		}
	}
}
