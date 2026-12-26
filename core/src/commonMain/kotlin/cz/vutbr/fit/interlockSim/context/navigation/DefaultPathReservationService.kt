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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.RouteFinder
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.PreconditionChanged
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.paths.PathInfoBuilder
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyListener
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.objects.tracks.areAllFreeOrOwnedBy
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.conflict.ConflictDetectedEvent
import cz.vutbr.fit.interlockSim.sim.emitRunAccountingEvent
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/** The endpoints of one `reservePath` request, for its refusal summary (Issue #1378). */
private data class ExhaustedRequest(
	val trainId: String,
	val start: DynamicPathSeparator,
	val target: DynamicPathSeparator
)

/**
 * Default implementation of path reservation service: the facade of the reservation kernel.
 *
 * ## Architecture
 *
 * The service owns the public entry points and the candidate loop of [reservePath]; every concern
 * behind them lives in one unit constructed here over the same registry and environment (SP12):
 * - **[RouteCandidateScreen]**: read-only candidate screening -- origin guards, rear-facing ends and
 *   divergent candidates (Steps 0, 1.5, 1.6)
 * - **[ReservationTargetDiscovery]**: which separators a route can be set to, and in which order
 * - **[CandidateCommitter]**: Steps 2c to 2i, everything that mutates state for one screened candidate
 *   and the rollback of exactly that candidate, working through [SwitchConfigurator] (switches),
 *   [RouteSignalConfigurator] (START and intermediate semaphores) and [ClearedSignalLedger] (which
 *   semaphore is lit for which train, and every reset to STOP)
 * - **[RouteReleaser]**: whole-route and per-block release, rollback and the approach-lock deferral window
 * - **[ReservationContentionTracker]**: blocked-path contention, reported only if it is still
 *   unresolved when the run ends
 * - **[DefaultReservationExpiry]**: the reservation TTL and the release of stale holdings
 * - **[PathReservationRegistry]**: ownership of blocks, switches and PathInfo
 *
 * Candidate paths come from [TopologyNavigator] (static topology) and, for InOut-to-InOut requests,
 * [RouteFinder]; dynamic block state (FREE/RESERVED/OCCUPIED) comes from [SimulationEnvironment].
 *
 * ## Atomic Reservation and Rollback
 *
 * A candidate is reserved all-or-nothing, and a failed candidate is undone completely without touching
 * the train's earlier hops. The candidate steps are listed at [reservePath]; the mutating ones, their
 * rollback rules and the merge-abort rollback (Issue #904) are documented at [CandidateCommitter].
 * Only a registry conflict ends the request with
 * [PathReservationService.ReservationResult.Conflict]; any other failure of a candidate -- a
 * TOCTOU `AlreadyReservedConflict` included -- rolls that candidate back and the loop tries the next.
 *
 * ## Thread Safety
 *
 * **NOT thread-safe.** Assumes single-threaded access to simulation state.
 *
 * @property navigator Static topology navigator for path finding
 * @property environment Simulation environment for dynamic block access
 * @property registry Ownership registry for tracking train reservations
 * @property pathInfoBuilder Builder for PathInfo metadata (Issue #295/#296 Phase 4)
 * @property routeFinder Cost-based route planner for InOut-to-InOut automatic route selection (Issue #597)
 * @property reservationTtlSimSeconds Simulated seconds a holding of un-entered blocks may go without a
 *   new block registration before [expireStaleReservations] releases it (Issue #1174); see
 *   [DEFAULT_RESERVATION_TTL_SIM_SECONDS]
 * @property nextTargetsOverride Test seam only (Issue #1390); `null` in production. Replaces the
 *   target list of [reservePathToAnyNextSemaphore], so a test can still offer a target whose only
 *   free route avoids the required `next` block and cover the bypass rollback, which real discovery
 *   no longer reaches on the swept fixtures
 * @property expiryClocks The context's [ExpiryClocks] (Issue #1484): a held train's expiry clocks stand still and
 *   restart from the end of the hold; [ExpiryClockReading.NONE] (nothing frozen, no floor) for a service built
 *   outside a simulation scope
 * @property expiryActObservers The context's [ExpiryActObservers] (Issue #1622): the slot the expiry's counted acts
 *   are reported to; an empty slot (the default, and every run but the GUI's) reports nothing
 * @since Issue #294 (Phase 2 of Issue #292)
 */
class DefaultPathReservationService(
	private val navigator: TopologyNavigator,
	private val environment: SimulationEnvironment,
	private val registry: PathReservationRegistry,
	private val pathInfoBuilder: PathInfoBuilder,
	private val routeFinder: RouteFinder,
	private val reservationTtlSimSeconds: Double = DEFAULT_RESERVATION_TTL_SIM_SECONDS,
	internal val nextTargetsOverride: ((DynamicPathSeparator, TrackSection) -> List<DynamicPathSeparator>)? = null,
	private val expiryClocks: ExpiryClockReading = ExpiryClockReading.NONE,
	private val expiryActObservers: ExpiryActObservers = ExpiryActObservers()
) : PathReservationService,
	ReservationTargetQuery,
	HeldSignalMarks,
	ExpiryDeadlineQuery {
	companion object {
		/**
		 * Default reservation TTL, in simulated seconds (Issue #1174).
		 *
		 * The same 60 simulated seconds as the dispatcher's
		 * `OrphanReservationSweeper.DEFAULT_STALE_AFTER_SIM_SECONDS` and the #943 WARN horizon of a
		 * train stalled on an ownership conflict: one horizon for "this holding is not being used".
		 * It is comfortably longer than a train on `vyhybna.xml` takes to enter a route it intends to
		 * travel, so a merely slow train is not mistaken for one that abandoned its route. It is read
		 * against simulation time only, never wall-clock time.
		 */
		const val DEFAULT_RESERVATION_TTL_SIM_SECONDS: Double = 60.0
	}

	init {
		require(reservationTtlSimSeconds > 0.0) {
			"reservationTtlSimSeconds must be positive, was $reservationTtlSimSeconds"
		}
	}

	// Contention and blocked-request tracking (Issue #612 follow-up): see [ReservationContentionTracker]
	// for why AllPathsBlocked is routine contention and only unresolved-at-end-of-run is reported.
	private val contention = ReservationContentionTracker(registry)

	/** The block-owner query and the per-candidate blocked-by record (Issue #1269). */
	private val blockerScan = CandidateBlockerScan(registry)

	/**
	 * The ids of the trains that currently have at least one blocked-path contention tracked.
	 *
	 * Exposed as `internal` purely so unit tests can observe the real tracker behind the release
	 * funnel's `clearBlockedTracking` wiring (the [RouteReleaser] constructed below is wired with
	 * `contention::clearBlockedTracking`); the destructive [runEndContentionFlush] cannot serve
	 * that pin, because it empties the map and drops ownerless entries. The tracker itself stays
	 * private: tests may observe the wiring, never seed or clear contention beside it.
	 */
	internal fun blockedTrainIds(): Set<String> = contention.blockedTrainIds()

	// ── Cleared-signal ledger and route signal configuration (Issue #1169, SP12.3) ──
	//
	// Which semaphore is lit for which train, and every reset back to STOP, live in
	// ClearedSignalLedger; clearing the START and intermediate semaphores of a reserved route
	// lives in RouteSignalConfigurator, which records each aspect it clears in the ledger.
	private val signalLedger = ClearedSignalLedger()

	private val signalConfigurator = RouteSignalConfigurator(environment, signalLedger)

	/** Sets, locks, registers and releases a candidate's switches (Issue #1170, SP12.4). */
	private val switchConfigurator = SwitchConfigurator(environment, registry)

	/** Reservation target discovery (Issue #1171): what a route can be set to, and in which order. */
	private val targetDiscovery = ReservationTargetDiscovery(navigator, environment, registry::getSwitchOwner)

	/**
	 * Read-only candidate geometry screening: origin guards, rear-facing and divergent candidates (Issue #1210).
	 * `internal`, like its sibling collaborators, so tests can build an expiry over the service's own screen.
	 */
	internal val candidateScreen = RouteCandidateScreen(registry, environment, targetDiscovery, pathInfoBuilder)

	// Route release and rollback, including the approach-lock deferral window (Issue #1168).
	private val releaser =
		RouteReleaser(
			registry = registry,
			resetSemaphoresForReleasedBlocks = signalLedger::resetSemaphoresForReleasedBlocks,
			resetClearedSemaphores = signalLedger::resetClearedSemaphores,
			resetSemaphoreSet = signalLedger::resetSemaphoreSet,
			clearBlockedTracking = contention::clearBlockedTracking
		)

	/**
	 * The dispatcher cancels approach locking deferred, which the kernel completes by itself (Issue #1664).
	 * `internal` so tests can read whether an entry is pending.
	 */
	internal val deferredCancels =
		DeferredCancelTable(
			registry,
			releaser::releasePathDetailed,
			releaser::releaseRouteChain,
			releaser::chainIdsOf,
			releaser::inBookingWindow
		)

	/**
	 * The one kernel-side reservation expiry (Issue #1174): the TTL, the candidate query and the
	 * release policy live in [DefaultReservationExpiry]; the service stays the single facade and
	 * exposes the trigger through [ReservationExpiry] (the #1152 allow-list keeps `ShuntingLoop`
	 * free of any reservation-service handle). `internal`, like its sibling collaborators: tests
	 * reach the counter through it, the real wiring included.
	 */
	internal val expiry =
		DefaultReservationExpiry(
			registry = registry,
			candidateScreen = candidateScreen,
			ttlSimSeconds = reservationTtlSimSeconds,
			expiryRelease = releaser::releasePathDetailed,
			expiryClocks = expiryClocks,
			actObservers = expiryActObservers,
			completeDeferredCancels = deferredCancels::complete
		)

	/**
	 * Candidate commit, finalize and rollback (Issue #1211, SP12.10); exposed so tests reach the
	 * committer through the service's real wiring.
	 */
	internal val candidateCommitter =
		CandidateCommitter(
			registry = registry,
			pathInfoBuilder = pathInfoBuilder,
			switchConfigurator = switchConfigurator,
			signalConfigurator = signalConfigurator,
			signalLedger = signalLedger,
			contention = contention,
			releaser = releaser,
			screen = candidateScreen
		)

	/** The commit-time re-check of a planned route (Issue #1465); read-only. */
	private val preconditionRecheck = PreconditionRecheck(registry, candidateScreen)

	/** Only the candidate that runs over [planned]'s sections, or every candidate without a plan (Issue #1465). */
	private fun List<List<TrackSection>>.restrictedTo(planned: PlannedRoute?): List<List<TrackSection>> =
		if (planned == null) this else filter(planned::matches)

	private fun findCandidatePaths(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		maxDepth: Int,
		topologicalPaths: Lazy<List<List<TrackSection>>>?
	): List<List<TrackSection>> {
		if (start is DynamicInOut && target is DynamicInOut) {
			val routes = routeFinder.findRoutes(start.staticRef, target.staticRef, environment)
			if (routes.isEmpty()) {
				logger.info { "reservePath: RouteFinder found no routes from $start to $target for $trainId" }
				return emptyList()
			}
			logger.debug {
				"reservePath: RouteFinder returned ${routes.size} route(s) for $trainId " +
					"(cheapest cost=${routes.first().cost})"
			}
			return routes.map { it.segments }
		}

		// Issue #1385: the bounded, cached, switch-legal enumeration, as the InOut branch and target
		// discovery use. The switch-blind findAllTopologicalPaths had no budget and listed phantom
		// reversals (20 480 paths for Praha S2 -> S11, none of them drivable). The list is the
		// navigator's cache entry: reservePath only reads it, never sorts or mutates it.
		return topologicalPaths?.value ?: navigator.findAllSwitchConstrainedPaths(start, target, maxDepth)
	}

	/**
	 * Find and reserve a free path from start to target separator.
	 *
	 * ## Algorithm Implementation
	 *
	 * When both [start] and [target] are [DynamicInOut] elements, [RouteFinder] is used
	 * to obtain cost-sorted candidate routes. The lowest-cost route is tried first.
	 * For other separator types (e.g. semaphore-to-InOut), the switch-legal BFS routes of
	 * [TopologyNavigator.findAllSwitchConstrainedPaths] are used instead (bounded and cached; Issue #1385).
	 *
	 * 0. Reject a non-oriented [start] (a switch — Issue #1188, see
	 *    [RouteCandidateScreen.rejectNonOrientedStart]), a non-oriented [target] (Issue #1200, see
	 *    [RouteCandidateScreen.rejectNonOrientedEnd]) and a [start] that is not contiguous with
	 *    the train's own footprint (Issue #893) — see [RouteCandidateScreen.rejectNonContiguousStart]
	 * 1. Obtain candidate paths (RouteFinder for InOut↔InOut, the switch-constrained TopologyNavigator
	 *    search otherwise -- a pair whose only paths reverse through a switch has no candidate and is
	 *    `NoPathExists`, Issue #1385), then screen
	 *    out rear-facing semaphore starts (1.4, Issue #1378), rear-facing ends (1.5, Issue #1064) and
	 *    candidates that diverge from the held route (1.6, Issue #1066) -- all before anything is
	 *    reserved, so the already-owned early return is screened too. The G4 checks of Step 2g and of
	 *    the already-owned START re-light stay as defence in depth.
	 * 2. For each remaining path in priority order (cheapest cost first for InOut routes):
	 *    a. Extract unique DynamicTrackBlocks from TrackSections and exclude those the train already
	 *       owns (2a.5; a path of only owned blocks is `reserveAlreadyOwnedPath`)
	 *    b. Check the remaining forward blocks are FREE or owned by the train
	 *    c. Atomically reserve the forward blocks with rollback on failure ([CandidateCommitter], 2c)
	 *    d. Register ownership in the registry (2d)
	 *    e-i. Configure switches and the START signal, light the intermediate semaphores, merge the
	 *       PathInfo and announce the reserved blocks ([CandidateCommitter], 2e to 2i)
	 *    Return Success if all steps succeed
	 * 3. If all paths fail, return appropriate failure result ([classifyExhaustedAttempt])
	 *
	 * ## Error Handling
	 *
	 * - Start not contiguous with the train's footprint → return NonContiguousStart
	 * - Start or target is not an OrientedPathSeparator (a switch) → return GeometricallyImpossible
	 * - Every candidate leaves a semaphore start from behind or is otherwise geometrically impossible →
	 *   return GeometricallyImpossible (one summary WARN per call that exhausts its candidates, Issue #1378)
	 * - RouteFinder returns empty list → return NoPathExists (clear failure, no crash)
	 * - TrackOperationException during setUpPath() → rollback and try next path
	 * - Registry conflict → roll back only the forward blocks THIS call reserved (never the
	 *   blocks the train already held, Issue #1025) and return Conflict result
	 * - Empty paths list → return NoPathExists
	 * - All paths blocked → return AllPathsBlocked
	 */
	override fun reservePath(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		maxDepth: Int
	): PathReservationService.ReservationResult {
		announceRouteRequest(trainId)
		// Issue #1174: a stale holding of another train must not refuse this request.
		expireStaleReservations(exceptTrainId = trainId)
		return reservePath(trainId, start, target, maxDepth, topologicalPaths = null)
	}

	/**
	 * See [PathReservationService.reservePlannedPath] (Issue #1465): the entry work of [reservePath] (the
	 * announcement and the stale-holding expiry, so the re-check reads the state after the entry's own
	 * expiry), then the internal [reservePath] with the plan.
	 *
	 * The depth is deliberately not a parameter and pins [DEFAULT_MAX_PATH_DEPTH] (review round of Issue
	 * #1465): that shared constant is load-bearing for the parity argument — "a fresh plan commits exactly
	 * as a request without one" reads the plain [reservePath]'s candidates on the same state, and that
	 * entry takes no depth from its caller either.
	 */
	override fun reservePlannedPath(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		planned: PlannedRoute
	): PathReservationService.ReservationResult {
		announceRouteRequest(trainId)
		expireStaleReservations(exceptTrainId = trainId)
		return reservePath(trainId, start, target, DEFAULT_MAX_PATH_DEPTH, topologicalPaths = null, planned = planned)
	}

	/**
	 * Announce one public route request ([reservePath], [reservePathToAny] or
	 * [reservePathToAnyNextSemaphore]) for the run's performance row (Issue #1306, Goal 6 SP8). Called
	 * once per public call; the internal per-target attempts never call it.
	 */
	private fun announceRouteRequest(trainId: String) =
		emitRunAccountingEvent(RunAccountingEvent.ReservePathCalled(trainId, currentSimulationTime()))

	/**
	 * [reservePath] with the topological candidate paths supplied by the caller (Issue #966).
	 *
	 * [topologicalPaths] must be `navigator.findAllSwitchConstrainedPaths(start, target, maxDepth)` (Issue
	 * #1385; the name predates the switch-legal enumeration); the `reservePathToAny` attempt loop takes it
	 * from [TargetAttempt.topologicalPaths]. It
	 * replaces that enumeration in the non-InOut↔InOut branch of candidate discovery and is read
	 * only there, so a caller that already enumerated the paths (for example to sort targets)
	 * does not enumerate them again. InOut↔InOut requests still go to [RouteFinder]. `null`
	 * means "enumerate here", exactly as the public overload does.
	 *
	 * The expiry-trigger cadence (Issue #1174) makes this form load-bearing: it runs NO expiry.
	 * The entry-point overloads ([reservePath], [reservePathToAny]) run the trigger at their top;
	 * the attempt loops call this one so no expiry can move the before/after snapshots their
	 * bypass rollback relies on. Do not "simplify" a `DEFAULT_MAX_PATH_DEPTH,
	 * topologicalPaths = null` call site back to the short overload — that would re-enable
	 * per-attempt expiry.
	 *
	 * Every route a commit opens is granted through here, so this is the one place the grant is recorded for a pending
	 * deferred cancel of the train (Issue #1664, [DeferredCancelTable.onGrant]); a planned reroute's replacement carries
	 * the id it replaces ([PlannedRoute.replacesRouteId]).
	 */
	internal fun reservePath(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		maxDepth: Int,
		topologicalPaths: Lazy<List<List<TrackSection>>>?,
		planned: PlannedRoute? = null
	): PathReservationService.ReservationResult =
		reserveCandidates(trainId, start, target, maxDepth, topologicalPaths, planned).also { result ->
			val granted = (result as? PathReservationService.ReservationResult.Success)?.routeId
			if (granted != null) deferredCancels.onGrant(trainId, granted, planned?.replacesRouteId)
		}

	/** The body of [reservePath], before the grant is recorded. */
	private fun reserveCandidates(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		maxDepth: Int,
		topologicalPaths: Lazy<List<List<TrackSection>>>?,
		planned: PlannedRoute?
	): PathReservationService.ReservationResult {
		// Step 0 (Issue #1188): a route runs signal-to-signal, so a non-oriented start (a switch)
		// is refused here, before any block is reserved or registered -- see
		// [RouteCandidateScreen.rejectNonOrientedStart] for the leak this prevents.
		candidateScreen.rejectNonOrientedStart(trainId, start, "reservePath")?.let { return it }
		// Step 0 (Issue #1200): the END-side twin -- a route can only end at a semaphore or an InOut.
		candidateScreen.rejectNonOrientedEnd(trainId, target, "reservePath")?.let { return it }
		// Issue #1465: a planned request re-checks its precondition against live state, before anything else
		// can refuse it, so the refusal carries N and D. `null` for every request without a plan.
		planned?.let { preconditionRecheck.firstChange(trainId, start, it) }?.let { return it }

		// Step 0 (Issue #893, task A-R1): a route may only start where the train actually is.
		// Checked BEFORE candidate-path discovery so it also governs the already-owned
		// early-return branch further down, which would otherwise report Success for a route
		// this train can never reach.
		candidateScreen.rejectNonContiguousStart(trainId, start)?.let { return it }

		val candidatePaths = findCandidatePaths(trainId, start, target, maxDepth, topologicalPaths).restrictedTo(planned)

		if (candidatePaths.isEmpty()) {
			return classifyZeroCandidates(trainId, start, target, maxDepth, planned)
		}

		// Tracks the first blocked (block, owningTrain) pair across all candidate paths, so
		// classifyExhaustedAttempt can record the contention when AllPathsBlocked is returned.
		var firstBlockedConflict: Pair<DynamicTrackBlock, String>? = null

		// Issue #903/#937: the permanent per-candidate impossibilities seen across candidates (classes at
		// GeometricallyImpossible): first reason and count, for the permanence gate of
		// classifyExhaustedAttempt.
		//
		// Step 1.4 (Issue #1378): a route must START at a signal facing the train. Screened before the
		// loop, so it also covers the already-owned early return, which granted a switch-free reversal
		// onto the train's own block. The screened-out candidates are folded into geometricFailures,
		// or the permanence gate's count == attemptedPaths could never hold for them.
		val (rearFacingStarts, startFacingUsable) = candidateScreen.screenRearFacingStarts(start, candidatePaths)

		// Step 1.5 (Issue #1064, G8): a route must END at a signal facing the train. Screened before
		// the loop — so before the already-owned early return and before any block, switch or signal
		// is touched — which leaves a refused candidate nothing to roll back. Screened-out candidates
		// are recorded like G4, so a request whose every candidate ends rear-facing is reported as a
		// permanent GeometricallyImpossible.
		val (rearFacingEnds, rearFacingUsable) = candidateScreen.screenRearFacingEnds(start, target, startFacingUsable)
		var geometricFailures =
			foldInCandidateOrder(
				candidatePaths.size,
				rearFacingStarts to startFacingUsable,
				rearFacingEnds to rearFacingUsable
			)

		// Step 1.6 (Issue #1066): a candidate that does not continue the route the train already
		// holds can never merge, so it is skipped here -- before anything is reserved, thrown or
		// cleared -- instead of at CandidateCommitter's Step 2i after all of that (same first-reason / count shape as
		// geometricFailures).
		val (divergentFailures, usableCandidates) =
			candidateScreen.screenDivergentCandidates(trainId, start, target, rearFacingUsable)

		// Issue #1269: what held each candidate refused on contention, for the AllPathsBlocked
		// result (a candidate refused for a permanent reason is not recorded).
		val blockedBy = mutableListOf<PathReservationService.BlockedCandidate>()

		// Step 2: Try each candidate path until we find a free one
		for ((index, path) in usableCandidates) {
			// Step 2a: Extract unique DynamicTrackBlocks from TrackSections
			val blocks = extractUniqueBlocks(path)
			logger.trace { "reservePath: Path has ${blocks.size} unique block(s)" }

			// Step 2a.5: Bug fix (Issue #296) - Filter out blocks already owned by this train
			// Blocks already owned (RESERVED or OCCUPIED) by this train should be excluded because:
			// 1. OCCUPIED: Train has already been there (blocks behind the train)
			// 2. RESERVED: Already reserved from a (possibly different) separator
			// Including owned blocks causes TOCTOU conflicts when trying to re-reserve from different separator.
			// The same form is shared with the Step 1.6 probe, see [excludingOwnedBy].
			val forwardBlocks = blocks.excludingOwnedBy(trainId)

			if (forwardBlocks.isEmpty()) {
				return reserveAlreadyOwnedPath(trainId, start, target, blocks, path)
			}

			// Step 2b: Check if all forward blocks are available (FREE or RESERVED by THIS train)
			if (!forwardBlocks.areAllFreeOrOwnedBy(trainId)) {
				// Capture a blocked (block, owner) pair for the AllPathsBlocked conflict warning.
				firstBlockedConflict = contention.findFirstBlockedConflict(forwardBlocks, trainId)
				blockedBy += blockerScan.scan(trainId, index, blocks)
				continue
			}

			// TOCTOU Note: Small window between the areAllFreeOrOwnedBy() check and
			// candidateCommitter.tryAtomicReservation() use.
			// This is acceptable because:
			// - Single-threaded access to simulation state (documented in class KDoc)
			// - candidateCommitter.tryAtomicReservation() has rollback logic if state changed
			// - Worst case: false positive on free check, caught during reservation, try next path
			//
			// Step 2c: Attempt atomic reservation with rollback (only forward blocks)
			val reservationResult = candidateCommitter.tryAtomicReservation(trainId, start, forwardBlocks)
			if (reservationResult != null) {
				// Reservation failed, try next path
				if (reservationResult is PathReservationService.ReservationResult.Conflict) {
					// Conflict indicates serious error, don't try other paths
					return reservationResult
				}
				blockedBy += blockerScan.scan(trainId, index, blocks)
				continue
			}

			// Step 2d: Register ownership in registry (atomic operation, only forward blocks).
			// A `null` outcome rejects this candidate and the loop tries the next one, exactly
			// like the former in-arm `continue`s: nothing follows this call in the loop body.
			val step =
				candidateCommitter.registerAndFinalizeCandidate(
					CandidateRequest(trainId, start, target, path, blocks, forwardBlocks, index),
					geometricFailures
				)
			val (updatedGeometricFailures, candidateOutcome) = step
			candidateOutcome?.let { return it }
			// A rejection that recorded no geometric failure is contention (a locked switch, a
			// merge abort): record what held the candidate (Issue #1269), with the required position of
			// a claim the committer met (Issue #1464).
			if (updatedGeometricFailures.count == geometricFailures.count) {
				blockedBy += blockerScan.scan(trainId, index, blocks, step.locked)
			}
			geometricFailures = updatedGeometricFailures
		}

		// All paths tried, all were blocked or impossible: classifyExhaustedAttempt applies the
		// Issue #937 permanence gate. Extracted so this branching stays out of reservePath's own
		// cyclomatic complexity count.
		return classifyExhaustedAttempt(
			ExhaustedRequest(trainId, start, target),
			geometricFailures,
			divergentFailures,
			firstBlockedConflict,
			candidatePaths.size,
			blockedBy
		)
	}

	/**
	 * Folds the Step 1.4 START failures and the Step 1.5 END failures into one record (Issue #1378).
	 * The counts add up; the reported reason is the one of the lower-indexed screened candidate, so the
	 * Issue #903 first-hit-wins still follows the candidate priority order and a request whose first
	 * candidate ends rear-facing keeps reporting its end (`RouteEndDirectionTest`).
	 *
	 * @param candidateCount the number of enumerated candidates the START screen received
	 * @param starts the START screen's failures and survivors
	 * @param ends the END screen's failures and survivors (screened from the START survivors)
	 */
	private fun foldInCandidateOrder(
		candidateCount: Int,
		starts: Pair<GeometricFailures, List<IndexedValue<List<TrackSection>>>>,
		ends: Pair<GeometricFailures, List<IndexedValue<List<TrackSection>>>>
	): GeometricFailures {
		val startSurvivors = starts.second.map { it.index }.toSet()
		val endSurvivors = ends.second.map { it.index }.toSet()
		val firstStartScreened = (0 until candidateCount).firstOrNull { it !in startSurvivors }
		// startSurvivors preserves the original ascending index order, so this firstOrNull finds the
		// same first END-screened position without re-deriving the survivor index list.
		val firstEndScreened = starts.second.firstOrNull { it.index !in endSurvivors }?.index
		val endFirst =
			firstEndScreened != null && (firstStartScreened == null || firstEndScreened < firstStartScreened)
		return if (endFirst) ends.first + starts.first else starts.first + ends.first
	}

	/**
	 * Step 2a.5's already-owned early-return branch of [reservePath]'s candidate loop: every
	 * block of the candidate is already owned by this train, so the branch only (re-)configures
	 * the START signal and registers/merges the PathInfo, and every exit reports
	 * [PathReservationService.ReservationResult.Success] (the redundant re-request no-op and
	 * the merge-abort signal reset are Goal 10 SP2b.9 / Issue #904; the PathInfo registration
	 * itself is Issue #296). Extracted (SonarCloud S3776, PR #1109) so this branching stays out
	 * of [reservePath]'s own cognitive complexity. Since Issue #1378 the branch is reachable only
	 * for a START that faces the train — Step 1.4 screens a rear-facing START before the loop —
	 * so the branch's own G4 re-light stays defence in depth.
	 */
	private fun reserveAlreadyOwnedPath(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		blocks: List<DynamicTrackBlock>,
		path: List<TrackSection>
	): PathReservationService.ReservationResult {
		// All blocks in this path are already owned by this train
		// Configure START semaphore before returning (may be from different position)
		// configureSemaphoreSignal is idempotent, safe to call multiple times
		// Issue #904: snapshot BEFORE configureAlreadyOwnedStartSignal so a merge abort
		// below can reset exactly what THIS call cleared, not a pre-existing reservation's
		// signal (mirrors CandidateCommitter's own Step 2g/2i snapshots).
		val clearedBeforeStart = signalLedger.snapshotClearedSemaphores(trainId)
		if (blocks.isNotEmpty()) {
			signalConfigurator.configureAlreadyOwnedStartSignal(trainId, start, blocks)
		}
		// FIX (Goal 10 SP2b.9 follow-up): a redundant re-request for a route this train
		// already holds to the same target (e.g. a stateless per-cycle LLM dispatcher
		// re-issuing request_route for a train it already granted a route to, since it
		// has no memory of its own prior tool calls) must be a no-op here. Re-registering
		// an identical PathInfo would duplicate every separator in the merge
		// (PathReservationRegistry.registerPathInfo / PathInfoMerger.merge), and a further
		// redundant call can hit the registry's 3rd-occurrence cycle-abort — silently
		// discarding the merge while this method still reports Success, an invisible
		// PathInfo/reality divergence that can strand the train permanently once it
		// reaches whatever depends on the discarded segment.
		val existingPathInfo = registry.getPathInfo(trainId)
		if (existingPathInfo != null && existingPathInfo.target == target) {
			contention.clearBlockedTracking(trainId)
			return PathReservationService.ReservationResult.Success(blocks)
		}

		// FIX (Issue #296): Register PathInfo for already-owned blocks
		val pathInfo = pathInfoBuilder.buildPathInfo(start, target, path)
		val mergeOutcome = registry.registerPathInfo(trainId, pathInfo)
		// Issue #904: this branch acquires no NEW blocks or switches -- the whole point is
		// that the train already owns everything -- so an abort has nothing to roll back on
		// that side. The only discrepancy a merge abort can leave here is a signal this call
		// just (re-)cleared for a merge that never happened; reset it back to STOP (G1),
		// still report Success since the train's actual block ownership is correct and
		// unchanged (traffic-simulation-expert ruling, Issue #904).
		signalLedger.resetSignalsIfMergeAborted(mergeOutcome, trainId, start, clearedBeforeStart)

		// Resolved -- this train is no longer contending for any block.
		contention.clearBlockedTracking(trainId)
		return PathReservationService.ReservationResult.Success(blocks)
	}

	/**
	 * Classifies the outcome of [reservePath] once every candidate path has been tried and none
	 * succeeded. Extracted so this branching stays out of [reservePath]'s own cyclomatic
	 * complexity count (Issue #903 review follow-up). This KDoc is the single home of the Issue #937
	 * permanence gate; the other copies of the rule link here.
	 *
	 * Reports `GeometricallyImpossible` only when **every** candidate failed geometrically
	 * (Issue #937). Permanence is a property of the whole request, not of one candidate: if any
	 * candidate was merely blocked it can free up, so the request is ordinary contention and the
	 * caller must wait and retry rather than give up. The distinction is load-bearing —
	 * [cz.vutbr.fit.interlockSim.sim.InOutWorker] throws `SimulationException` on
	 * `GeometricallyImpossible` instead of waiting, and the dispatcher's perception tells the model
	 * not to retry the request, so a mixed attempt misreported as permanent parks a train for the
	 * rest of the run.
	 *
	 * Issue #903's first-hit-wins still governs *which reason is reported* — the earliest geometric
	 * reason is the most informative. What changed is the permanence gate, which is an AND over
	 * candidates rather than an OR. Candidates that fail for other reasons (atomic-reservation
	 * failure, a merge abort past PathInfoMerger's Step 0a) record nothing, so the `count == attemptedPaths` equality
	 * treats them as non-geometric, which is the safe direction: an unproven candidate must not
	 * contribute to a verdict of permanent impossibility.
	 *
	 * Issue #1066: a candidate screened out at Step 1.6 because it does not continue the route the
	 * train holds is counted in [divergentFailures] and contributes to the same permanence gate.
	 * When every candidate is geometric-or-divergent, the result is `DivergesFromHeldRoute` (the
	 * actionable one: the divergent candidate may work once the held route is extended or
	 * cancelled). Before this, that precondition failed only at CandidateCommitter's Step 2i (after the candidate had
	 * reserved and thrown things), recorded nothing here, and the outcome collapsed to
	 * `AllPathsBlocked` -- "track busy" -- although no block was busy.
	 *
	 * Otherwise: no [BlockEvent.ReservationConflictDetected] emission here (Goal 3) -- a
	 * blocked-path outcome is routine "path busy, will retry" contention for the
	 * collision-warning layer. The contention is recorded so [runEndContentionFlush] can
	 * surface it if it never resolves before the run ends (see
	 * [ReservationContentionTracker]'s class KDoc). [ConflictDetectedEvent] (Goal 9 SP1) IS emitted
	 * mid-run (it does not trigger an automatic simulation pause, so it can be delivered without the
	 * false-positive-pause problem that led to the Goal 3 restriction) -- but only the FIRST time a
	 * given (trainId, block) contention is observed; see [ReservationContentionTracker.recordContentionAndEmitIfNew].
	 *
	 * Issue #1378: logs one summary line per `reservePath` call that exhausts its candidates
	 * ([logRefusalSummary]); the start-direction
	 * failures of Step 1.4 arrive folded into [geometricFailures], like G8's.
	 */
	private fun classifyExhaustedAttempt(
		request: ExhaustedRequest,
		geometricFailures: GeometricFailures,
		divergentFailures: GeometricFailures,
		firstBlockedConflict: Pair<DynamicTrackBlock, String>?,
		attemptedPaths: Int,
		blockedBy: List<PathReservationService.BlockedCandidate>
	): PathReservationService.ReservationResult {
		val result =
			classifyExhaustedOutcome(
				request,
				geometricFailures,
				divergentFailures,
				firstBlockedConflict,
				attemptedPaths,
				blockedBy
			)
		logRefusalSummary(request, result, geometricFailures, divergentFailures, attemptedPaths)
		return result
	}

	/**
	 * The one summary line per `reservePath` call that exhausts its candidates (Issue #1378), replacing
	 * the per-candidate WARN storm. Per exhausting call, not per outer request: `reservePathToAny` and
	 * `reservePathToAnyNextSemaphore` call
	 * `reservePath` once per target, so a refused multi-target request logs one line per target tried.
	 * the per-candidate detail (`SwitchConfigurator`'s Issue #742 line, the screens' skip lines) is at
	 * DEBUG. WARN only for a permanent refusal (`GeometricallyImpossible`, `DivergesFromHeldRoute`),
	 * which the caller must not retry; DEBUG for `AllPathsBlocked`, routine contention polled every tick.
	 * "blocked" counts every candidate that failed for a non-permanent reason.
	 *
	 * Not every refusal passes here. A call with no candidate at all returns `NoPathExists` before the
	 * loop and logs its own line of the same `reservePath: refused` family ([logNoPathRefusal], Issue
	 * #1393); the Step 0 endpoint guards log their own dedicated WARN lines.
	 */
	private fun logRefusalSummary(
		request: ExhaustedRequest,
		result: PathReservationService.ReservationResult,
		geometricFailures: GeometricFailures,
		divergentFailures: GeometricFailures,
		attemptedPaths: Int
	) {
		val summary = {
			val blocked = attemptedPaths - geometricFailures.count - divergentFailures.count
			"reservePath: refused '${request.trainId}' ${separatorLabel(request.start)} -> " +
				"${separatorLabel(request.target)}: ${geometricFailures.count} geometric " +
				"(first: ${geometricFailures.reason ?: "none"}), ${divergentFailures.count} divergent, " +
				"$blocked blocked of $attemptedPaths candidate(s); per-candidate detail at DEBUG " +
				"(SwitchConfigurator, RouteCandidateScreen)"
		}
		if (result is PathReservationService.ReservationResult.AllPathsBlocked) {
			logger.debug(summary)
		} else {
			logger.warn(summary)
		}
	}

	/**
	 * The one refusal line of a `reservePath` call that returns `NoPathExists` because it found no
	 * candidate path (Issue #1393), in the [logRefusalSummary] family so a consumer counting
	 * `reservePath: refused` lines sees this shape too.
	 *
	 * WARN: `NoPathExists` is permanent, not contention -- the answer is topology-only and does not
	 * change on retry (`InOutWorker` throws, `MultiTrainLoop` records `NO_ROUTE`), the same class as
	 * the WARN refusals of [logRefusalSummary]. Since Issue #1385 two Praha tests pin this line's
	 * refusal count (the S2 -> S11 pin of `PathReservationStartDirectionPrahaTest`, whose one expected
	 * service WARN is exactly this line, and the `reservePath: refused` prefix count of
	 * `SignalTargetSwitchConstrainedPrahaTest`, S14 -> S15): a level change or removing the line must
	 * move those pins, while changes to the tail wording stay free. Like [logRefusalSummary] it is
	 * per call, so `reservePathToAny` logs one line per unreachable target it tries.
	 *
	 * Since Issue #1385 the empty candidate list means "no switch-legal route": the switch-constrained
	 * search completed and found none (an over-budget search logs [logInconclusiveRefusal] instead,
	 * Issue #1464). The line says so since Issue #1402; its one wording pin is
	 * `PathReservationNoPathRefusalLineTest`. The claim holds for the navigator's own search; with an injected
	 * finder the empty list can also mean "or a foreign finder returned none".
	 */
	private fun logNoPathRefusal(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator
	) {
		logger.warn {
			"reservePath: refused '$trainId' ${separatorLabel(start)} -> ${separatorLabel(target)}: " +
				"no switch-legal route, 0 candidate(s) (NoPathExists)"
		}
	}

	/**
	 * The verdict of a `reservePath` call that found no candidate (Issue #1464): `RouteSearchInconclusive`
	 * when the search behind the empty list stopped at its node budget, `NoPathExists` otherwise.
	 *
	 * It reads the navigator's structured outcome ([routeSearch]) under the same key the candidate list
	 * came from -- `(start, target, maxDepth)`, or for an InOut pair the static cells at
	 * [DEFAULT_MAX_PATH_DEPTH], as [DefaultRouteFinder][cz.vutbr.fit.interlockSim.pathfinding.DefaultRouteFinder]
	 * asks -- so in a simulation context it is a cache hit and adds no search. Outside a simulation context
	 * the navigator does not cache (`cacheRoutes = false`), so this repeats the search, and over budget a
	 * second WARN line and budget event follow. Runs only after zero candidates, so no grant changes.
	 * Both refusals list the signals facing the train from [start] as alternatives (a shorter hop; for
	 * `NoPathExists` since Issue #1402), from one read; an InOut start has none. With a [planned] route
	 * (Issue #1465) the empty list is the restricted one, so the answer is the plan's ROUTE change,
	 * without a search.
	 *
	 * Cost: every `NoPathExists` refusal now runs the facing walk and its per-target `probeRoutes` (cache hits
	 * in a simulation context; outside one, `cacheRoutes = false`, each refusal adds enumerations, and an
	 * over-budget hop probe could add a budget event on an otherwise plain NoPath refusal; no shipped network
	 * reaches the budget). Depth edge: with a `maxDepth` below [DEFAULT_MAX_PATH_DEPTH] the alternatives could
	 * name the requested target itself, because the facing filter probes at the default depth (harmless).
	 *
	 * The producer assumption (PR #1552 review, Copilot thread PRRT_kwDOQyJ9Cc6-alOv): candidates for an
	 * InOut pair come from the injected [routeFinder], and the zero-candidate verdict re-queries the
	 * service's own navigator under the assumed key `(static start, static target,
	 * [DEFAULT_MAX_PATH_DEPTH])`, matching `DefaultRouteFinder` (the only wired implementation) and every
	 * internal call site's depth.
	 *
	 * A finder not backed by this navigator gets the navigator's own verdict with the fallback arm
	 * `NoPathExists`, and only the navigator's own budget can grade the refusal `RouteSearchInconclusive` --
	 * accepted, no grant impact, counts unchanged; `PathReservationForeignFinderFallbackTest` pins the
	 * fallback arm.
	 */
	private fun classifyZeroCandidates(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		maxDepth: Int,
		planned: PlannedRoute?
	): PathReservationService.ReservationResult {
		// Issue #1465: the planned sections are no live candidate of the pair.
		planned?.let { return preconditionRecheck.routeChange(trainId, it, separatorLabel(start), separatorLabel(target)) }
		val search =
			if (start is DynamicInOut && target is DynamicInOut) {
				navigator.routeSearch(start.staticRef, target.staticRef, DEFAULT_MAX_PATH_DEPTH)
			} else {
				navigator.routeSearch(start, target, maxDepth)
			}
		// One facing-signal list for both refusals (Issue #1402), read on this refusal path only.
		val alternatives = candidateScreen.facingNextSignalNames(start)
		if (search is RouteSearch.BudgetExceeded) {
			val inconclusive =
				PathReservationService.ReservationResult.RouteSearchInconclusive(
					nodeBudget = search.nodeBudget,
					expandedNodes = search.expandedNodes,
					alternatives = alternatives
				)
			logInconclusiveRefusal(trainId, start, target, inconclusive)
			return inconclusive
		}
		logNoPathRefusal(trainId, start, target)
		return PathReservationService.ReservationResult.NoPathExists(alternatives)
	}

	/**
	 * The one refusal line of a `reservePath` call whose route search stopped at its node budget (Issue
	 * #1464), in the [logRefusalSummary] family (`reservePath: refused`). WARN: the refusal is permanent
	 * for the identical request, like [logNoPathRefusal]'s.
	 */
	private fun logInconclusiveRefusal(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		inconclusive: PathReservationService.ReservationResult.RouteSearchInconclusive
	) {
		logger.warn {
			"reservePath: refused '$trainId' ${separatorLabel(start)} -> ${separatorLabel(target)}: " +
				"route search stopped after ${inconclusive.expandedNodes} expanded nodes " +
				"(budget ${inconclusive.nodeBudget}), 0 candidate(s) (RouteSearchInconclusive)"
		}
	}

	/** The verdict [classifyExhaustedAttempt] returns; the refusal rules live on its KDoc. */
	private fun classifyExhaustedOutcome(
		request: ExhaustedRequest,
		geometricFailures: GeometricFailures,
		divergentFailures: GeometricFailures,
		firstBlockedConflict: Pair<DynamicTrackBlock, String>?,
		attemptedPaths: Int,
		blockedBy: List<PathReservationService.BlockedCandidate>
	): PathReservationService.ReservationResult {
		// Issue #1066: a divergent candidate (it does not continue the held route) is as permanent as
		// a geometric one, so the two together satisfy the permanence gate. When any candidate is
		// divergent the actionable reason is "extend from the held target or cancel the route
		// first" -- that candidate may well work once the held route is gone, whereas a
		// geometric reason cannot say so. A mix with a merely busy candidate stays ordinary
		// contention (below).
		if (divergentFailures.reason != null &&
			divergentFailures.count + geometricFailures.count == attemptedPaths
		) {
			return PathReservationService.ReservationResult.DivergesFromHeldRoute(
				heldTarget =
					registry.getPathInfo(request.trainId)?.let { separatorLabel(it.target) }
						?: "unknown",
				reason = divergentFailures.reason
			)
		}
		// A geometric failure is recorded only classified (recordGeometricFailureOnce, Issue #1464), so `first`
		// is set exactly when `reason` is, and its detail is that reason.
		val firstGeometric = geometricFailures.first
		if (firstGeometric != null && geometricFailures.count == attemptedPaths) {
			return PathReservationService.ReservationResult.GeometricallyImpossible(
				firstGeometric.detail,
				firstGeometric,
				geometricFailures.count
			)
		}
		firstBlockedConflict?.let { (blockedBlock, owningTrain) ->
			contention.recordContentionAndEmitIfNew(request.trainId, blockedBlock, owningTrain)
		}
		return PathReservationService.ReservationResult.AllPathsBlocked(attemptedPaths, blockedBy)
	}

	/** Delegates to [ReservationContentionTracker.openContentions], owners named by [getBlockOwner] (Issue #1305). */
	override fun openContentions(): List<OpenContention> = contention.openContentions(::getBlockOwner)

	/** Delegates to [ReservationContentionTracker.blockedSeconds] (Issue #1305). */
	override fun blockedSeconds(now: Double): Map<String, Double> = contention.blockedSeconds(now)

	/** See [ExpiryDeadlineQuery.expiresAt] (Issue #1249); answered by [DefaultReservationExpiry]. */
	override fun expiresAt(trainId: String): Double? = expiry.expiresAt(trainId)

	/** The total of [DefaultReservationExpiry.expiredHoldingCount] (Issue #1360). */
	override val expiredHoldingCount: Int
		get() = expiry.expiredHoldingCount

	/** The total of [DefaultReservationExpiry.expiredTailCount] (Issue #1360). */
	override val expiredTailCount: Int
		get() = expiry.expiredTailCount

	/** The total of [DefaultReservationExpiry.wholeHoldingExpiryActs] (Issue #1476). */
	override val wholeHoldingExpiryActs: Int
		get() = expiry.wholeHoldingExpiryActs

	/** The total of [DefaultReservationExpiry.tailExpiryActs] (Issue #1476). */
	override val tailExpiryActs: Int
		get() = expiry.tailExpiryActs

	/** The total of [DefaultReservationExpiry.requestExpiryActs] (Issue #1476). */
	override val requestExpiryActs: Int
		get() = expiry.requestExpiryActs

	/**
	 * The end-of-run flush, delegating to [ReservationContentionTracker.flushUnresolvedConflicts]
	 * (Issue #612, #1167). A held `internal` value, not an implemented interface: an override of an
	 * internal interface member would stay public in this public class, and a cast would reach it
	 * from any module (Issue #1460 review). Its only reader is `DefaultSimulationContext.run`.
	 */
	internal val runEndContentionFlush: RunEndContentionFlush =
		RunEndContentionFlush(contention::flushUnresolvedConflicts)

	/** See [RouteReleaser.releasePath]. */
	override fun releasePath(trainId: String): List<DynamicTrackBlock> = releaser.releasePath(trainId)

	/** See [RouteReleaser.releasePathDetailed] (Issue #1050 approach locking). */
	override fun releasePathDetailed(trainId: String): PathRelease = releaser.releasePathDetailed(trainId)

	/** See [RouteRenewalStep.renewRoute] (Issue #1589): the registry's route record counts the renewal. */
	override fun renewRoute(routeId: Long): HeldRoute? = registry.renewRoute(routeId)

	/** See [RouteRenewalStep.routeRenewalTotals] (Issue #1589 row (b)): the registry's route records keep them. */
	override fun routeRenewalTotals(liveRoutesAt: Double?): RouteRenewalTotals = registry.routeRenewalTotals(liveRoutesAt)

	/** See [RouteReleaser.releaseRouteChain] (Issue #1469 PR-B). */
	override fun releaseRouteChain(routeId: Long): RouteChainRelease = releaser.releaseRouteChain(routeId)

	/** See [DeferredCancelTable.rememberTrainCancel] (Issue #1664). */
	override fun rememberDeferredTrainCancel(
		trainId: String,
		author: ActionAuthor?
	): Boolean = deferredCancels.rememberTrainCancel(trainId, author)

	/** See [DeferredCancelTable.rememberRouteCancel] (Issue #1664). */
	override fun rememberDeferredRouteCancel(
		routeId: Long,
		author: ActionAuthor?
	): Boolean = deferredCancels.rememberRouteCancel(routeId, author)

	/** See [DeferredCancelTable.completed] (Issue #1664). */
	override fun completedDeferredCancels(): List<CompletedDeferredCancel> = deferredCancels.completed()

	/** See [PathReservationService.hasClearedSignals]; answered by [ClearedSignalLedger.hasClearedSignals]. */
	override fun hasClearedSignals(trainId: String): Boolean = signalLedger.hasClearedSignals(trainId)

	/**
	 * See [PathReservationService.recordExternalClearedSemaphore]. Delegates directly to the
	 * same [ClearedSignalLedger.recordClearedSemaphore] used internally by [reservePath], so an external caller's
	 * write is folded into the single ledger this service already maintains -- see
	 * [PathReservationService.recordExternalClearedSemaphore] for why this is the fix for Issue #893's
	 * task A6 (G6 single signal ledger).
	 */
	override fun recordExternalClearedSemaphore(
		trainId: String,
		semaphore: DynamicRailSemaphore
	) {
		signalLedger.recordClearedSemaphore(trainId, semaphore)
	}

	override fun signalClearedFor(semaphore: DynamicRailSemaphore): String? = signalLedger.clearedFor(semaphore)

	override fun markHeldSignal(semaphore: DynamicRailSemaphore) = signalLedger.markHeld(semaphore)

	override fun unmarkHeldSignal(semaphore: DynamicRailSemaphore) = signalLedger.unmarkHeld(semaphore)

	override fun isHeldSignal(semaphore: DynamicRailSemaphore): Boolean = signalLedger.isHeld(semaphore)

	override fun proceedSuppressedDuringHold(semaphore: DynamicRailSemaphore): Boolean =
		signalLedger.proceedSuppressedDuringHold(semaphore)

	override fun markEmergencyStopped(
		semaphore: DynamicRailSemaphore,
		drainTick: Long
	) = signalLedger.markEmergencyStopped(semaphore, drainTick)

	override fun isEmergencyStopSetAt(
		semaphore: DynamicRailSemaphore,
		drainTick: Long
	): Boolean = signalLedger.isEmergencyStopSetAt(semaphore, drainTick)

	override fun liftEmergencyStop(semaphore: DynamicRailSemaphore) = signalLedger.liftEmergencyStop(semaphore)

	override fun clearEmergencyStops() = signalLedger.clearEmergencyStops()

	override fun isEmergencyStopped(semaphore: DynamicRailSemaphore): Boolean = signalLedger.isEmergencyStopped(semaphore)

	override fun isProceedWithheld(semaphore: DynamicRailSemaphore): Boolean = signalLedger.isProceedWithheld(semaphore)

	/**
	 * Check if a path is currently available.
	 *
	 * ## Implementation
	 *
	 * 1. Find all switch-constrained paths (`findAllSwitchConstrainedPaths`)
	 * 2. For each path, check if all blocks are FREE
	 * 3. Return true if at least one free path exists
	 *
	 * For the switch-CONSTRAINED semantics (Issue #797 follow-up) see
	 * [ReservationTargetDiscovery.isPathAvailableFor], which carries the full rationale.
	 */
	override fun isPathAvailable(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int
	): Boolean =
		targetDiscovery.isPathAvailableFor(start, target, maxDepth, ownerTrainId = null, failFastOverBudget = true)

	override fun reservePathToAnyNextSemaphore(
		trainId: String,
		start: DynamicPathSeparator,
		next: TrackSection
	): PathReservationService.ReservationResult {
		announceRouteRequest(trainId)
		return reserveToAnyNextSemaphoreVia(trainId, start, next)
	}

	/**
	 * The body of [reservePathToAnyNextSemaphore] for a known forward [next] section, shared by both
	 * public overloads; it announces nothing itself, so each public call is counted once (Issue #1306).
	 */
	private fun reserveToAnyNextSemaphoreVia(
		trainId: String,
		start: DynamicPathSeparator,
		next: TrackSection
	): PathReservationService.ReservationResult {
		logger.debug {
			"reservePathToAnyNextSemaphore: ENTRY POINT for $trainId - " +
				"start=$start (${start::class.simpleName}), " +
				"next=$next (${next::class.simpleName})"
		}

		// Find ALL reachable semaphores via this track section
		val semaphores = nextTargetsOverride?.invoke(start, next) ?: targetDiscovery.findNextSemaphoresVia(start, next)
		if (semaphores.isEmpty()) {
			logger.debug {
				"reservePathToAnyNextSemaphore: No semaphores found from $start via $next"
			}
			return PathReservationService.ReservationResult.NoPathExists()
		}

		logger.debug {
			"reservePathToAnyNextSemaphore: Found ${semaphores.size} semaphore(s): $semaphores"
		}

		// Extract the DynamicTrackBlock from the 'next' parameter for validation
		val nextBlock = next.getTrackBlock() as? DynamicTrackBlock
		if (nextBlock == null) {
			logger.warn {
				"reservePathToAnyNextSemaphore: next parameter is not a DynamicTrackBlock: $next"
			}
			return PathReservationService.ReservationResult.NoPathExists()
		}

		// Try to reserve path to each semaphore until one succeeds
		var lastResult: PathReservationService.ReservationResult? = null
		var attemptCount = 0
		// Issues #937, #1066: geometric or divergent targets; see classifyExhaustedSemaphores.
		var permanentAttempts = 0
		for (semaphore in semaphores) {
			attemptCount++
			logger.trace {
				"reservePathToAnyNextSemaphore: Attempting reservation to $semaphore (attempt $attemptCount/${semaphores.size})"
			}

			// Capture the semaphores this train already has cleared before this attempt, so a
			// bypass-rollback can reset only what THIS candidate cleared (the before/after delta)
			// and not a pre-existing reservation's signals.
			val clearedBefore = signalLedger.snapshotClearedSemaphores(trainId)
			// Same before/after delta for the blocks the train already owns (rationale at
			// releaseBypassRollbackBlocks): registerAtomic is idempotent for already-owned blocks, so
			// the snapshot is stable across the attempt.
			val blocksBefore = registry.getBlocks(trainId).toSet()
			// Same reason on the switch and PathInfo sides (PR #901 review): a successful bypass
			// candidate has already locked/registered its switches (CandidateCommitter's Step 2f)
			// and merged its PathInfo (Step 2i) before the bypass check below can reject it. The
			// snapshots let the rollback undo exactly what THIS candidate added on those two sides.
			val switchesBefore = registry.getSwitches(trainId).toSet()
			val pathInfoBefore = registry.getPathInfo(trainId)

			val result = reservePath(trainId, start, semaphore, DEFAULT_MAX_PATH_DEPTH, topologicalPaths = null)

			when (result) {
				is PathReservationService.ReservationResult.Success -> {
					// FIX: validate the reserved path goes through the required 'next' block. Defence in
					// depth since Issue #1390: discovery offers a target only when a simple switch-legal
					// route through `next` reaches it (the offer-time drivability filter), so a target
					// whose every route avoids `next` is never offered and no swept fixture reaches this
					// branch any more. It still guards a target that is also reachable without `next`
					// (a loop), where reservePath may pick the route that avoids `next`.
					if (!result.reservedBlocks.contains(nextBlock)) {
						logger.debug {
							"reservePathToAnyNextSemaphore: Path to $semaphore rejected (doesn't use required next block)"
						}
						// reservePath already cleared this candidate's semaphores
						// (configureStartSignal / configureIntermediateSemaphores). Releasing the
						// blocks without resetting them would leave a proceed aspect standing over
						// freed track -- the evergreen-aspect defect #847 fixes on the other release
						// paths. Reset exactly the semaphores this candidate cleared (the delta),
						// never the train's whole set, which may still hold a live reservation.
						val clearedByThisCandidate =
							signalLedger.snapshotClearedSemaphores(trainId) - clearedBefore
						signalLedger.resetSemaphoreSet(trainId, clearedByThisCandidate)
						// Release the wrongly reserved path -- only the blocks THIS candidate newly
						// reserved (see releaseBypassRollbackBlocks).
						releaseBypassRollbackBlocks(trainId, result.reservedBlocks, blocksBefore, result.routeId)
						// The transaction must also be complete on the switch and PathInfo sides
						// (PR #901 review): a successful bypass candidate locked/registered its
						// switches and merged its PathInfo inside reservePath. Leaving either behind
						// keeps track locked the train never reserved (blocking other trains) and
						// navigation metadata pointing through a route that was just released
						// (steering THIS train onto the rejected path).
						val candidateSwitches = registry.getSwitches(trainId) - switchesBefore
						switchConfigurator.releaseCandidateSwitches(trainId, candidateSwitches)
						// PathInfo cannot be un-merged (merge has cycle-guard abort semantics), so
						// restore the pre-attempt snapshot registered value instead.
						registry.restorePathInfo(trainId, pathInfoBefore)
						lastResult = recordBlocked(lastResult, attemptCount)
						continue
					}

					// Success! Path reserved and validated to use the required 'next' block
					signalConfigurator.configureBypassStartSignal(trainId, start, result.reservedBlocks)

					logger.debug {
						"reservePathToAnyNextSemaphore: Successfully reserved path to $semaphore via required next block"
					}
					return result
				}

				is PathReservationService.ReservationResult.AllPathsBlocked -> {
					// This semaphore blocked, try next one
					logger.trace { "reservePathToAnyNextSemaphore: Path to $semaphore blocked, trying next" }
					lastResult = recordBlocked(lastResult, attemptCount)
					continue
				}

				is PathReservationService.ReservationResult.Conflict, is PreconditionChanged -> {
					// Conflict indicates serious error, don't try other paths
					logger.warn {
						"reservePathToAnyNextSemaphore: Conflict detected, aborting: $result"
					}
					return result
				}

				// Issue #1385: as permanent as a geometric target (counted for classifyExhaustedSemaphores) and
				// logged like one, at TRACE: reservePath already WARNs once, and InOutWorker retries repeat it.
				// Issue #1464: an over-budget search is as permanent, and its own value is recorded.
				is PathReservationService.ReservationResult.NoPathExists,
				is PathReservationService.ReservationResult.RouteSearchInconclusive -> {
					logger.trace { "reservePathToAnyNextSemaphore: no switch-legal route to $semaphore ($result)" }
					permanentAttempts++
					lastResult = recordAttemptResult(lastResult, result)
					continue
				}

				is PathReservationService.ReservationResult.NonContiguousStart -> {
					// The start itself is unusable for this train (Issue #893). Every remaining
					// candidate shares that same start, so trying them would produce the identical
					// rejection -- abort and surface the reason to the caller.
					// Issue #1457: the only caller here is InOutWorker's entry attempt, and a
					// NonContiguousStart is now the refused route the worker waits out -- this line
					// would WARN on every STALE_ORIGIN_RETRY_SECONDS retry, one level down from the
					// worker's INFO first denial and its one WARNING per train. A caller that must
					// treat the refusal as loud logs its own WARN on the returned result.
					logger.debug {
						"reservePathToAnyNextSemaphore: aborting, start is not contiguous with " +
							"'$trainId': ${result.reason}"
					}
					return result
				}

				// Issue #903: candidate-specific (unlike NonContiguousStart, which is about
				// `start`), so keep trying; recordAttemptResult preserves the geometric reason
				// over a later AllPathsBlocked if every candidate exhausts.
				is PathReservationService.ReservationResult.GeometricallyImpossible -> {
					logger.trace {
						"reservePathToAnyNextSemaphore: Path to $semaphore geometrically impossible " +
							"(${result.reason}), trying next"
					}
					permanentAttempts++
					lastResult = recordAttemptResult(lastResult, result)
				}

				// Issue #1066: counted because recordAttemptResult keeps only the LAST result, so
				// classifyExhaustedSemaphores needs the count to spot a mix with a busy semaphore.
				is PathReservationService.ReservationResult.DivergesFromHeldRoute -> {
					permanentAttempts++
					lastResult = recordAttemptResult(lastResult, result)
				}
			}
		}

		// All semaphores tried, none reservable.
		return classifyExhaustedSemaphores(lastResult, permanentAttempts, attemptCount)
	}

	/**
	 * Final classification for [reservePathToAnyNextSemaphore] once every target semaphore has been
	 * tried, and (Issue #1401) for [reservePathToAny] once every target has been tried, applying
	 * Issue #937's permanence gate to the outer aggregation. [caller] names the calling method in the
	 * DEBUG line; its default keeps the text the line had before Issue #1401.
	 *
	 * A permanent verdict — geometric, (Issue #1066) divergent from the held route, (Issue #1385) no
	 * switch-legal route at all, or (Issue #1464) an over-budget search — may stand
	 * only if **every** attempted semaphore was permanent ([permanentAttempts] ==
	 * [attemptCount]). If even one was merely blocked it can free up, so the
	 * attempt is contention and the caller must wait rather than throw — the same rule
	 * [classifyExhaustedAttempt] applies to a single `reservePath`'s candidates, and its KDoc
	 * carries the full rationale.
	 *
	 * A gated mix reports [attemptCount] and an empty `blockedBy`: the blocked target's own list is not
	 * the last result, and the permanent targets have none. Any other exhausted set returns [lastResult]
	 * unchanged — an all-permanent set its permanent class, a set ending on a blocked target that
	 * target's own [PathReservationService.ReservationResult.AllPathsBlocked].
	 *
	 * Extracted so [reservePathToAnyNextSemaphore] stays within its method-length budget.
	 * `internal` so tests can pin the all-divergent branch directly: since Issue #1188 no legal
	 * (oriented, contiguous) origin on `vyhybna.xml` reaches it through the real scan.
	 */
	internal fun classifyExhaustedSemaphores(
		lastResult: PathReservationService.ReservationResult?,
		permanentAttempts: Int,
		attemptCount: Int,
		caller: String = "reservePathToAnyNextSemaphore"
	): PathReservationService.ReservationResult {
		logger.debug {
			"$caller: all $attemptCount path(s) exhausted " +
				"($permanentAttempts permanently refused)"
		}
		val permanentVerdict =
			lastResult is PathReservationService.ReservationResult.GeometricallyImpossible ||
				lastResult is PathReservationService.ReservationResult.DivergesFromHeldRoute ||
				lastResult is PathReservationService.ReservationResult.NoPathExists ||
				lastResult is PathReservationService.ReservationResult.RouteSearchInconclusive
		if (permanentVerdict && permanentAttempts < attemptCount) {
			return PathReservationService.ReservationResult.AllPathsBlocked(attemptCount)
		}
		return lastResult ?: PathReservationService.ReservationResult.AllPathsBlocked(attemptCount)
	}

	/**
	 * Release the blocks of a bypass-rollback candidate (the wrongly reserved path that did not
	 * use the required next block). Each block goes through [BlockRollbackStep.rollbackBlock], like
	 * [CandidateCommitter.rollbackUnconfigurableCandidate]'s: `cancelPathSetup` from the block's own
	 * `reservedFrom` (not the caller's `start`) under a try, then the registry entry, the approach-lock
	 * deferral and any stale switch lock. Unlike that rollback, each block that leaves the registry
	 * is then announced as released, because the candidate's successful [reservePath] already
	 * announced it as reserved (Issue #961).
	 *
	 * Only the candidate's NEW blocks — those not in [blocksBefore] (the train's ownership
	 * snapshot taken before this candidate's [reservePath]) — are released. A bypass candidate's
	 * alternative route may reuse blocks the train already holds from a live reservation; releasing
	 * those would unregister the live reservation and strand a mid-journey train. This mirrors the
	 * caller's semaphore delta reset (`clearedByThisCandidate = clearedAfter - clearedBefore`).
	 * Blocks already owned are skipped entirely — both `cancelPathSetup` (which would drive a live
	 * RESERVED block to FREE) and `unregisterBlock` — so the pre-existing reservation is undisturbed.
	 *
	 * [routeId] is the route the candidate's commit opened (`ReservationResult.Success.routeId`); it is
	 * withdrawn before any block is freed, so the rolled-back try uses no route id (Issue #1469). A block
	 * that [BlockRollbackStep.rollbackBlock] cannot free stays owned by the train but in no route (a
	 * pre-existing failure mode; `PlanningSnapshotLiveComparator` reports such a block as "in no route").
	 */
	private fun releaseBypassRollbackBlocks(
		trainId: String,
		reservedBlocks: List<DynamicTrackBlock>,
		blocksBefore: Set<DynamicTrackBlock>,
		routeId: Long?
	) {
		// Issue #1469 (ruling R1 (f)): a failed try uses no route id. Withdraw the route this candidate's
		// commit opened first, while it still has every block, before the rollback below frees them.
		// Blast-radius guard (no reordering, no code hardening): a throwing withdrawRoute check here
		// would abort the rollback and leave the blocks registered behind the STOPped signals -- a
		// code-bug failure mode, not an expected one.
		routeId?.let {
			registry.withdrawRoute(it)
			deferredCancels.onWithdraw(trainId, it)
		}
		val simTime = currentSimulationTime()
		reservedBlocks.forEach { block ->
			// Skip blocks the train already owned before this candidate: they belong to a live
			// reservation and must not be cancelled or unregistered.
			if (block in blocksBefore) {
				return@forEach
			}
			// Unlike every other rollback, this candidate's reservePath SUCCEEDED and announced each
			// new block as reserved, so each block it rolls back is announced as released, exactly
			// once, or the event-driven reservation counters never return to zero (Issue #961, #1081).
			if (blockRollbackStep.rollbackBlock(trainId, block)) {
				emitBlockReleased(block, trainId, simTime)
			}
		}
	}

	override fun reservePathToAnyNextSemaphore(
		trainId: String,
		start: OrientedPathSeparator
	): PathReservationService.ReservationResult {
		logger.debug {
			"reservePathToAnyNextSemaphore: Finding path from oriented separator $start for $trainId"
		}

		announceRouteRequest(trainId)
		// Steps 1–3: resolve the forward track section from the separator's orientation
		val (dynamicStart, next) =
			targetDiscovery.resolveForwardSection(start, "reservePathToAnyNextSemaphore")
				?: return PathReservationService.ReservationResult.NoPathExists()

		logger.info {
			"reservePathToAnyNextSemaphore: Selected next track section: $next"
		}

		// Step 4: Delegate to the shared body (not the public overload: this call is already counted)
		logger.debug {
			"reservePathToAnyNextSemaphore: Continuing with the resolved forward section next=$next"
		}
		return reserveToAnyNextSemaphoreVia(trainId, dynamicStart, next)
	}

	override fun findNextReservationTarget(
		start: OrientedPathSeparator,
		ownerTrainId: String?
	): DynamicPathSeparator? = findReservationTargetCandidates(start, ownerTrainId).firstOrNull { it.available }?.separator

	override fun findReservationTargetCandidates(
		start: OrientedPathSeparator,
		ownerTrainId: String?
	): List<ReservationTargetCandidate> = targetDiscovery.findReservationTargetCandidates(start, ownerTrainId)

	override fun isPathToAnyNextSemaphoreAvailable(
		start: PathSeparator,
		next: TrackSection?
	): Boolean = targetDiscovery.isAnyNextTargetAvailable(start, next)

	/**
	 * Get all blocks currently reserved by a train.
	 */
	override fun getReservedBlocks(trainId: String): List<DynamicTrackBlock> = registry.getBlocks(trainId)

	override fun getBlockOwner(block: DynamicTrackBlock): String? = blockerScan.ownerOf(block)

	/**
	 * Get all blocks currently physically occupied by a train.
	 */
	override fun getOccupiedBlocks(trainId: String): List<DynamicTrackBlock> = registry.getOccupiedBlocks(trainId)

	/**
	 * Implementation of reservePathToAny: try every whole-network target in priority order until
	 * one reservation succeeds.
	 *
	 * The targets and their order — InOuts before semaphores, opposite-side InOuts before same-side
	 * ones, shortest first — come from [ReservationTargetDiscovery.reservePathToAnyTargets], whose
	 * KDoc carries the ordering rationale. This method is the attempt loop:
	 * - try each target in priority order and return the first Success;
	 * - return immediately on Conflict (serious error) or NonContiguousStart (the start is
	 *   unusable for every target);
	 * - if all fail: NoPathExists when there was no target, else the permanence gate
	 *   [classifyExhaustedSemaphores] (Issue #1401): a permanent refusal (GeometricallyImpossible,
	 *   DivergesFromHeldRoute, NoPathExists) stands only when every target was refused permanently;
	 *   a set with a blocked target whose last result is permanent ends as AllPathsBlocked(target
	 *   count) with an empty `blockedBy`; otherwise the last target's result as it is (an
	 *   AllPathsBlocked then carries the last target's candidate count and `blockedBy`).
	 *
	 * Called rarely (when a train needs a new path, ~once per train per network traversal), so the
	 * target list is recomputed per call rather than cached: each call's targets carry lazy path
	 * lists ([TargetAttempt], Issue #966) valid for exactly that one call. The order itself
	 * carries no dynamic state: it follows from the network's endpoint set and the static topology;
	 * occupancy is only evaluated later, per attempt.
	 *
	 * @param trainId Unique identifier for the train
	 * @param start Starting path separator (typically a semaphore)
	 * @return ReservationResult indicating success or failure reason
	 */
	override fun reservePathToAny(
		trainId: String,
		start: DynamicPathSeparator
	): PathReservationService.ReservationResult {
		announceRouteRequest(trainId)
		logger.debug {
			"reservePathToAny: Searching for available targets from $start for $trainId"
		}
		// Issue #1174: once per request, not per target -- the attempts below call the internal overload.
		expireStaleReservations(exceptTrainId = trainId)

		// Issue #1188: a non-oriented start (a switch) is refused once, here. reservePath would
		// refuse it too, before its candidate-path enumeration, but only after STEP 1 had already
		// discovered every target, and then once per target with the same reason and warning.
		// Refusing up front skips the target discovery and the repeated calls.
		candidateScreen.rejectNonOrientedStart(trainId, start, "reservePathToAny")?.let { return it }
		check(start is OrientedPathSeparator) {
			"reservePathToAny: start is not oriented, which the Issue #1188 guard above makes impossible"
		}

		// Steps 1-3: target discovery and prioritization (see ReservationTargetDiscovery)
		val attempts = targetDiscovery.reservePathToAnyTargets(start)

		logger.debug {
			"reservePathToAny: Target order (InOuts first): " +
				attempts.joinToString(", ") { it.target.toString() }
		}

		// ========================================
		// STEP 4: Reservation Attempts
		// ========================================
		// Try each target in priority order until a reservation succeeds.
		// This is a greedy algorithm: return first success, don't try to find "optimal" path.
		//
		// **Why greedy is correct:**
		// - Targets are already sorted by preference (opposite-side, short paths first)
		// - First success is guaranteed to be the best available option
		// - Trying all paths to find "optimal" would be wasteful (dynamic state changes anyway)
		var lastResult: PathReservationService.ReservationResult? = null
		// Issue #1401: permanent refusals, counted for the shared permanence gate (classifyExhaustedSemaphores).
		var permanentAttempts = 0

		for (attempt in attempts) {
			val target = attempt.target
			val result = reservePath(trainId, start, target, DEFAULT_MAX_PATH_DEPTH, attempt.topologicalPaths)

			when (result) {
				is PathReservationService.ReservationResult.Success -> {
					logger.debug {
						"reservePathToAny: Successfully reserved path from $start to $target for $trainId"
					}
					return result
				}

				is PathReservationService.ReservationResult.Conflict -> {
					// Conflict indicates serious error (race condition or registry corruption)
					// Abort immediately - don't try other targets
					logger.warn {
						"reservePathToAny: Conflict detected at ${result.conflictingBlock}, aborting"
					}
					return result
				}

				// Issue #1465: unreachable, this loop passes no precondition (only reservePlannedPath does).
				is PreconditionChanged -> {
					return result
				}

				is PathReservationService.ReservationResult.NonContiguousStart -> {
					// The start is unusable for this train (Issue #893); every remaining target
					// shares it, so continuing would repeat the same rejection once per target
					// and each repetition costs a full candidate-path enumeration.
					logger.warn {
						"reservePathToAny: aborting, start is not contiguous with '$trainId': ${result.reason}"
					}
					return result
				}

				is PathReservationService.ReservationResult.AllPathsBlocked -> {
					// Contention: this target can clear, try the next one
					// The race-condition pins in PathReservationMultiTrainRaceConditionsTest match this wording.
					logger.trace { "reservePathToAny: Path to $target blocked, trying next target" }
					lastResult = result
				}

				// Issue #1401: a permanent refusal of this target only (not of `start`), so keep trying;
				// counted so the gate below can tell an all-permanent set from a mix with a blocked target.
				is PathReservationService.ReservationResult.GeometricallyImpossible,
				is PathReservationService.ReservationResult.DivergesFromHeldRoute,
				is PathReservationService.ReservationResult.RouteSearchInconclusive,
				is PathReservationService.ReservationResult.NoPathExists -> {
					// The race-condition pins in PathReservationMultiTrainRaceConditionsTest match this wording.
					logger.trace {
						"reservePathToAny: Path to $target permanently refused ($result), trying next target"
					}
					permanentAttempts++
					lastResult = result
				}
			}
		}

		// ========================================
		// STEP 5: All Targets Failed
		// ========================================
		// No available path found after trying all targets.
		if (attempts.isEmpty()) {
			logger.warn { "reservePathToAny: No targets found from $start" }
			return PathReservationService.ReservationResult.NoPathExists()
		}

		logger.warn {
			"reservePathToAny: No available path from $start for $trainId " +
				"(tried ${attempts.size} targets, all blocked or unreachable)"
		}

		// Issue #1401: the same permanence gate as reservePathToAnyNextSemaphore
		return classifyExhaustedSemaphores(lastResult, permanentAttempts, attempts.size, caller = "reservePathToAny")
	}

	// ========== Private helper methods ==========

	/**
	 * Single write path for [reservePathToAnyNextSemaphore]'s `lastResult` tracker (Issue #903).
	 *
	 * `GeometricallyImpossible` is a PERMANENT impossibility (classes listed at
	 * [PathReservationService.ReservationResult.GeometricallyImpossible]; every target here is a
	 * semaphore, so a non-oriented end cannot arise), not ordinary contention: once seen for one
	 * candidate semaphore, it must win over any later contention result (`AllPathsBlocked`,
	 * `NoPathExists`, or the bypass-rollback branch's `AllPathsBlocked`) so the caller --
	 * [cz.vutbr.fit.interlockSim.sim.InOutWorker] on the train-navigation path -- throws
	 * [cz.vutbr.fit.interlockSim.exceptions.SimulationException]
	 * instead of spinning on `waitUntil(pathFree)` retrying a path that will never become
	 * available. Before Issue #903's fix, the `AllPathsBlocked` / `NoPathExists` / bypass-rollback
	 * branches wrote `lastResult` directly and silently overwrote an earlier geometric result.
	 *
	 * Also implements first-hit-wins among multiple geometric candidates: the first reason is
	 * kept as the most informative for diagnostics.
	 *
	 * Extracted so every `lastResult` assignment in [reservePathToAnyNextSemaphore] routes through
	 * one helper, making the priority self-enforcing and keeping each call site a single line
	 * (the loop body stays under its line-count threshold).
	 */
	private fun recordAttemptResult(
		current: PathReservationService.ReservationResult?,
		candidate: PathReservationService.ReservationResult
	): PathReservationService.ReservationResult =
		if (current is PathReservationService.ReservationResult.GeometricallyImpossible) current else candidate

	/**
	 * Convenience for [recordAttemptResult] wrapping the common
	 * [PathReservationService.ReservationResult.AllPathsBlocked] case, keeping the two
	 * `lastResult` call sites in [reservePathToAnyNextSemaphore] single-line (the fully
	 * qualified `AllPathsBlocked(attemptCount)` argument would otherwise exceed the line
	 * length limit and force a multi-line form that pushes the method over its length cap).
	 */
	private fun recordBlocked(
		current: PathReservationService.ReservationResult?,
		attemptCount: Int
	): PathReservationService.ReservationResult =
		recordAttemptResult(current, PathReservationService.ReservationResult.AllPathsBlocked(attemptCount))

	/**
	 * Kernel-side reservation expiry (Issue #1174, absorbs #975; the stalled tail of a train on the
	 * track, Issue #1220): the loop tick, judging every train. The policy, the phase-2 progress state
	 * and the containment live in [DefaultReservationExpiry]; the release goes only through
	 * [RouteReleaser.releasePathDetailed] -- never [releasePath] or a raw registry removal -- and no
	 * block a train stands on is ever released.
	 */
	override fun expireStaleReservations(): Int = expiry.expireStale(exceptTrainId = null)

	/**
	 * [expireStaleReservations] at the top of a request by [exceptTrainId], which is exempt (the
	 * Issue #1174 ruling D8 rationale is at [DefaultReservationExpiry.expireStale]). [reservePath] and
	 * [reservePathToAny] call this at their top. The expiry runs before the Step 0 guards, so a request
	 * that is then refused (`GeometricallyImpossible`, `NonContiguousStart`) can still expire other
	 * trains' stale holdings -- correct, as a stale holding is stale regardless and the loop would
	 * expire it within one control tick (2 simulated seconds) anyway.
	 */
	internal fun expireStaleReservations(exceptTrainId: String): Int = expiry.expireStale(exceptTrainId)

	/** See [RouteReleaser.unregister]; the train's pending deferred cancel goes with it (Issue #1664). */
	override fun unregister(trainId: String): List<DynamicTrackBlock> {
		deferredCancels.forget(trainId)
		return releaser.unregister(trainId)
	}

	/** See [RouteReleaser.unregisterBlock]. */
	override fun unregisterBlock(
		trainId: String,
		block: DynamicTrackBlock
	): Boolean = releaser.unregisterBlock(trainId, block)

	override fun dropFreedBlock(
		trainId: String,
		block: DynamicTrackBlock
	): Boolean = releaser.dropFreedBlock(trainId, block)

	override fun releaseBlock(
		trainId: String,
		block: DynamicTrackBlock
	): Boolean = releaser.releaseBlock(trainId, block)

	/**
	 * The rollback-only per-block step, delegating to [RouteReleaser.rollbackBlock] (Issue #961). A held
	 * `internal` value, not an implemented interface: an override of the internal [BlockRollbackStep]
	 * member would stay public in this public class, and a cast would reach it from any module
	 * (Issue #1546, the same leak #1460 closed for [runEndContentionFlush]). Its in-class reader is the
	 * bypass rollback ([releaseBypassRollbackBlocks]); [CandidateCommitter] calls the releaser directly.
	 */
	internal val blockRollbackStep: BlockRollbackStep = BlockRollbackStep(releaser::rollbackBlock)

	/**
	 * See [PathReservationService.resetSemaphoresForReleasedBlocks]; delegates to
	 * [ClearedSignalLedger.resetSemaphoresForReleasedBlocks] (Issue #1169).
	 *
	 * @since Issue #893 (phase alpha, task A3)
	 */
	override fun resetSemaphoresForReleasedBlocks(
		trainId: String,
		blocks: Collection<DynamicTrackBlock>
	) {
		signalLedger.resetSemaphoresForReleasedBlocks(trainId, blocks)
	}

	override fun addBlockOccupancyListener(listener: BlockOccupancyListener) {
		registry.addBlockOccupancyListener(listener)
	}

	override fun removeBlockOccupancyListener(listener: BlockOccupancyListener) {
		registry.removeBlockOccupancyListener(listener)
	}

	/** See [RouteReleaser.emitBlockReleased]. */
	private fun emitBlockReleased(
		block: DynamicTrackBlock,
		trainId: String,
		simTime: Double
	) = releaser.emitBlockReleased(block, trainId, simTime)
}
