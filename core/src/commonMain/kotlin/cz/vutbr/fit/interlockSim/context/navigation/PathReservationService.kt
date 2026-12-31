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

import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyListener
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason

/** Path-search depth bound shared by this interface's `maxDepth` defaults and the discovery enumeration. */
internal const val DEFAULT_MAX_PATH_DEPTH = 100

/**
 * Service for finding and reserving free paths in railway network.
 *
 * ## Purpose
 *
 * Provides dispatcher logic for path reservation with atomic all-or-nothing semantics:
 * - Find candidate paths (`RouteFinder` or `TopologyNavigator`)
 * - Filter by block availability (must be FREE)
 * - Reserve blocks atomically (rollback on partial failure)
 * - Track train ownership of blocks
 *
 * This is the reservation half of the Path Discovery Restructuring (Issue #292); the implementation is
 * [DefaultPathReservationService], a facade over the SP12 reservation units listed in its class KDoc.
 *
 * ## Atomic Reservation Guarantee
 *
 * All reservation operations are atomic:
 * - **Success**: All blocks reserved, train owns the path
 * - **Partial failure**: All changes rolled back, no blocks reserved
 * - **Conflict detection**: Prevents multiple trains from reserving same block
 *
 * ## Design Principles
 *
 * - **State lives in collaborators**: the implementation keeps a `ClearedSignalLedger`, a
 *   `ReservationContentionTracker` and a `DefaultReservationExpiry` across calls, besides the registry
 * - **Registry separation**: Ownership tracking delegated to PathReservationRegistry
 * - **Navigator delegation**: Path finding delegated to `RouteFinder` and TopologyNavigator
 * - **Transaction semantics**: Either all blocks reserved or none
 *
 * ## Use Cases
 *
 * 1. **Train path setup** - Reserve path before train enters network
 * 2. **Dynamic rerouting** - Find and reserve alternative path when preferred route is blocked
 * 3. **Conflict resolution** - Detect and prevent path conflicts between trains
 * 4. **Path release** - Free all blocks when train completes journey
 *
 * ## Separation of Concerns
 *
 * This interface is intentionally separated from:
 * - **Static topology** - Path finding (handled by TopologyNavigator)
 * - **Train navigation** - Following reserved paths (handled by [TrainNavigationService])
 * - **Simulation execution** - Runtime state management (handled by SimulationContext)
 *
 * ## Thread Safety
 *
 * **NOT thread-safe.** All operations assume single-threaded access to the network state.
 *
 * @see TopologyNavigator
 * @see PathReservationRegistry
 * @since Issue #294 (Phase 2 of Issue #292)
 */
interface PathReservationService :
	ApproachLockedPathRelease,
	BlockOwnerQuery,
	BlockReleaseSteps,
	ContentionQuery,
	ExpiryTotalsQuery,
	ReservationExpiry,
	RouteRenewalStep,
	SignalClearanceQuery {
	/**
	 * Result of a path reservation attempt.
	 *
	 * ## Success Case
	 *
	 * ```kotlin
	 * val result = service.reservePath(trainId, start, target)
	 * if (result is ReservationResult.Success) {
	 *     val blocks = result.reservedBlocks
	 *     // Train can now enter the path
	 * }
	 * ```
	 *
	 * ## Failure Cases
	 *
	 * - **NoPathExists**: No switch-legal route between start and target (Issue #1385)
	 * - **RouteSearchInconclusive**: The bounded route search exceeded its budget (Issue #1464)
	 * - **AllPathsBlocked**: Route(s) exist but all are occupied/reserved
	 * - **Conflict**: Attempted to reserve block already owned by different train
	 * - **NonContiguousStart**: The start separator is nowhere near the requesting train
	 * - **GeometricallyImpossible**: The request can never succeed as asked (Issue #903)
	 * - **DivergesFromHeldRoute**: Every candidate leaves the route the train already holds (Issue #1066)
	 *
	 * [NoPathExists] means no candidate path (or, for `reservePathToAny`, no target) existed. Once
	 * targets were tried, `reservePathToAny` and `reservePathToAnyNextSemaphore` report a permanent class
	 * ([GeometricallyImpossible], [DivergesFromHeldRoute], [NoPathExists]) only when every target was
	 * refused permanently; a set with a merely blocked target ends as [AllPathsBlocked] (Issues #937,
	 * #1401).
	 */
	sealed class ReservationResult {
		/**
		 * Reservation succeeded. All blocks are now reserved for the train.
		 *
		 * @property reservedBlocks List of blocks reserved in path order (start to target)
		 */
		data class Success(
			val reservedBlocks: List<DynamicTrackBlock>,
			/**
			 * The id of the route record this commit opened ([PathReservationRegistry.heldRoute], Issue
			 * #1469); `null` on the already-owned branch, which adds no block and opens no route.
			 */
			val routeId: Long? = null
		) : ReservationResult()

		/**
		 * No switch-legal route between start and target: the search completed and found none (Issue
		 * #1385). An over-budget search is [RouteSearchInconclusive] instead (Issue #1464).
		 *
		 * This indicates a network topology issue (dead-end, disconnected network, or a pair whose only
		 * paths reverse through a switch); it does not change on retry.
		 *
		 * A class with a defaulted field, not a `data object`, since Issue #1402: compare by value
		 * (`is NoPathExists`), not by identity.
		 *
		 * @property alternatives the separators (signals or exits) facing the train from a semaphore start
		 *   (Issue #1402, the list [RouteSearchInconclusive] carries); empty for an InOut start and for the
		 *   refusals that found no target at all (`reservePathToAny`, `reservePathToAnyNextSemaphore`)
		 */
		data class NoPathExists(
			val alternatives: List<String> = emptyList()
		) : ReservationResult()

		/**
		 * The switch-constrained route search stopped at its node budget before it found a candidate, so
		 * there is no answer about the pair (Issue #1464, 1B-SP4 D3). Classified only after zero
		 * candidates, from the navigator's cached search, so it adds no search.
		 *
		 * Every consumer treats it as [NoPathExists]: permanent (the answer is cached per pair and the
		 * topology never changes), not retried, counted as "no route". No shipped network reaches the
		 * budget.
		 *
		 * @property nodeBudget the search's node budget
		 * @property expandedNodes the nodes the search expanded before it stopped
		 * @property alternatives the signals facing the train from a semaphore start (a shorter hop);
		 *   empty for an InOut start
		 */
		data class RouteSearchInconclusive(
			val nodeBudget: Int,
			val expandedNodes: Int,
			val alternatives: List<String>
		) : ReservationResult()

		/**
		 * Path(s) exist but all are blocked (OCCUPIED or RESERVED by other trains).
		 *
		 * @property attemptedPaths Number of candidate paths that were checked
		 * @property blockedBy What kept each busy candidate out (Issue #1269, Goal 9B demand 1): one
		 *   [BlockedCandidate] per candidate refused on contention, in the order the candidates were
		 *   tried. A candidate refused for a permanent reason (geometric, divergent) is not listed:
		 *   no release can make it reservable. Filled by [reservePath]. [reservePathToAny] passes the
		 *   last target's list through when that target was blocked, so its indices are relative to that
		 *   target's candidate list; when a blocked target is followed by permanently refused ones, the
		 *   permanence gate (Issue #1401) reports the target count as [attemptedPaths] and an empty list.
		 *   [reservePathToAnyNextSemaphore] reports it empty. A request is
		 *   granted once ANY listed candidate is free, and a candidate is free once ALL its
		 *   blockers are gone (an OR of ANDs).
		 */
		data class AllPathsBlocked(
			val attemptedPaths: Int,
			val blockedBy: List<BlockedCandidate> = emptyList()
		) : ReservationResult() {
			/** Every train named by [blockedBy], in first-seen order. */
			val blockingTrains: Set<String>
				get() = blockedBy.flatMapTo(linkedSetOf()) { it.blockingTrains }
		}

		/**
		 * Reservation conflict detected during atomic reservation.
		 *
		 * This indicates a race condition or logic error. In a well-designed system,
		 * this should not occur because availability is checked before reservation.
		 *
		 * @property conflictingBlock The block that caused the conflict
		 * @property existingOwner The train that already owns the block
		 */
		data class Conflict(
			val conflictingBlock: DynamicTrackBlock,
			val existingOwner: String
		) : ReservationResult()

		/**
		 * The requested `start` separator is not contiguous with the requesting train's current
		 * authority: it bounds none of the blocks the train holds in the
		 * [PathReservationRegistry] and none of the blocks it physically occupies.
		 *
		 * Reserving such a route would lock track somewhere the train is not. The train cannot
		 * reach it, so it never occupies and never releases those blocks; every other train is
		 * held out of them until an orphan sweeper (if any) reclaims the reservation. Observed
		 * live on `exampleGui shuntingLoopAI 333`, where a correctly *directed* but wrongly
		 * *placed* route stalled the whole station (Issue #893).
		 *
		 * Deliberately distinct from [AllPathsBlocked]: that one is ordinary contention and a
		 * caller should simply retry next tick, whereas this one will never succeed while the
		 * train stays where it is — the caller (or the LLM dispatcher behind it) has to ask for
		 * a different origin. Collapsing the two hides a dispatcher-output defect inside a
		 * routine-traffic counter.
		 *
		 * ## Who guards which route-origin case (ruling D8)
		 *
		 * | Origin case | Guarded by |
		 * |---|---|
		 * | Train on the network (footprint non-empty) | kernel, `RouteCandidateScreen.rejectNonContiguousStart` |
		 * | Train queued (footprint empty) | tool, `RequestRouteTool.queuedOriginError` (self-disabling, see below) |
		 * | Train not entered, any command source (scripts, replay too) | translator, `NotEnteredOriginGuard` (#1657) |
		 * | Any other caller of `reservePath` | no queued-train protection |
		 *
		 * The kernel guard is this result. The tool guard is self-disabled with no InOut names or no
		 * `DispatchLoopSensorPort`. The translator guard (Issue #1657) covers a queued train and an approved
		 * one that has not entered and holds no route: it refuses `ORIGIN_NOT_AT_TRAIN_POSITION` for a
		 * `ReservePath` or V1 `RequestRoute` whose origin is not the train's entry InOut, so a raw command
		 * that skipped the tool cannot lock track the train cannot reach. It is inert with no InOuts in the
		 * route table.
		 *
		 * Ruling D8 (2026-10-01, traffic-simulation-expert): the tool layer stays the owner of the
		 * queued-train half. A train with **no** footprint at all (neither registered nor occupied
		 * blocks) passes the kernel check vacuously, because tightening it would reject every
		 * legitimate train-entry reservation (an entry InOut with an empty footprint, by design).
		 * Pinned by `PathReservationContiguityTest` ("a train with no footprint at all passes
		 * vacuously").
		 *
		 * @property startName Name of the offending start separator (or its `toString()` when
		 *   the separator carries no name).
		 * @property reason English explanation naming the start and, when the train has a
		 *   footprint, the separators that *would* have been legal starts.
		 * @property legalStarts the legal starts that [reason] lists, sorted (Issue #1464)
		 * @since Issue #893 (phase alpha, task A-R1)
		 */
		data class NonContiguousStart(
			val startName: String,
			val reason: String,
			val legalStarts: List<String> = emptyList()
		) : ReservationResult()

		/**
		 * The request was **permanently** impossible, not merely busy. This KDoc is the single home of
		 * the impossibility classes; other KDoc links here instead of repeating them.
		 *
		 * The classes, by where they are detected:
		 * - **Request level**, refused before any candidate is discovered: a non-oriented route origin
		 *   (Issue #1188) or a non-oriented route end (Issue #1200) -- the endpoint is not an
		 *   [OrientedPathSeparator], i.e. it is a switch.
		 * - **Candidate level**: a rear-facing START semaphore (G4, Issue #903; screened before
		 *   anything is reserved since Issue #1378, so it also refuses a switch-free reversal onto
		 *   the train's own block and an already-owned sub-route re-requested from behind), a
		 *   rear-facing END semaphore (G8, Issue #1064) -- the semaphore faces away from the requested
		 *   direction of travel -- or an unconfigurable switch, one that cannot be set to the position
		 *   the route requires.
		 *
		 * Deliberately distinct from [AllPathsBlocked]: that one is ordinary contention (a block
		 * occupied/reserved by another train) and clears on its own, so a caller should simply
		 * retry next tick. This one will never succeed for the identical request while the
		 * network topology and signal facings stay as they are -- the caller (or the LLM
		 * dispatcher behind it) has to ask for a different route. Collapsing the two hides a
		 * dispatcher-output defect inside a routine-traffic counter, exactly the malformation
		 * class [NonContiguousStart] (Issue #893) was carved out of [AllPathsBlocked] to fix
		 * (`PATH_RESERVATION_ARCHITECTURE.md` §5: G4 and the contiguity precondition are "the
		 * same malformation class -- a route the train cannot actually use").
		 *
		 * One route request returns it for the candidate-level classes only when **every** attempted
		 * candidate hits one of them (the Issue #937 permanence gate, documented at
		 * `DefaultPathReservationService.classifyExhaustedAttempt`): a mix with a merely blocked
		 * candidate stays [AllPathsBlocked]. Across the targets of [reservePathToAnyNextSemaphore],
		 * a target's [GeometricallyImpossible] wins over the contention results of later targets
		 * (Issue #903, first-hit-wins; traffic-simulation-expert ruling: that one target is
		 * permanently impossible is real information regardless of what other targets did).
		 *
		 * @property reason English explanation of which impossibility class fired. For a candidate-level
		 *   class it names the candidate that hit it; for a non-oriented route origin or end it names the
		 *   offending endpoint, because no candidate exists yet.
		 * @property failure the same first failure, machine-readable (Issue #1464): its
		 *   [GeometricFailure.detail] equals [reason]. No default, so every producer classifies.
		 * @property count how many candidates failed geometrically; `1` for a request-level class
		 * @since Issue #903
		 */
		data class GeometricallyImpossible(
			val reason: String,
			val failure: GeometricFailure,
			val count: Int = 1
		) : ReservationResult()

		/**
		 * Every candidate was refused because it either does not continue the route the train already
		 * holds or is geometrically impossible, and at least one candidate diverged. A divergent
		 * candidate's PathInfo would start somewhere other than the stored PathInfo's target, violating
		 * the PathInfo merge precondition (Issue #1066). Typical shape: a train standing at `zA` whose
		 * stored route ends at `doA2` asks for a route that diverges from it at switch `vA`. `start` is
		 * contiguous with the train, yet the merge cannot succeed while the stored target stays there.
		 *
		 * The precondition is evaluated before the candidate touches anything, so nothing was
		 * reserved, thrown or cleared: no block, switch, signal or PathInfo changed.
		 *
		 * Deliberately distinct from [AllPathsBlocked]: that one is ordinary contention and a
		 * caller should simply retry next tick, whereas this request cannot succeed while the
		 * stored route ends at the same target. The caller (or the LLM dispatcher behind it) has
		 * to extend from the held target or cancel the route first. Also distinct from
		 * [GeometricallyImpossible], which is permanent for the network topology; this one is a
		 * property of the train's *current route* and clears once that route is completed or
		 * cancelled.
		 *
		 * Reported only under the Issue #937 permanence gate
		 * (`DefaultPathReservationService.classifyExhaustedAttempt`): a merely busy candidate keeps the
		 * attempt ordinary contention, exactly as for [GeometricallyImpossible].
		 *
		 * @property heldTarget Name of the stored route's target separator (e.g. `doB2`).
		 * @property reason English explanation naming the held target and the candidate start.
		 * @since Issue #1066
		 */
		data class DivergesFromHeldRoute(
			val heldTarget: String,
			val reason: String
		) : ReservationResult()

		/**
		 * A [PlannedRoute] whose precondition no longer holds at the drain (Issue #1465, SP3.10): the
		 * origin, a section, a switch or the route itself changed between the snapshot the request was
		 * planned on and the drain. Returned only by [reservePlannedPath], before anything is reserved,
		 * locked, cleared or merged, so nothing is rolled back. Not contention: nothing is recorded as
		 * blocked.
		 *
		 * @property snapshotTick N, copied from the plan
		 * @property drainTick D, copied from the plan
		 * @property change the first unmet precondition
		 * @property reason English text naming N, D and the change
		 */
		data class PreconditionChanged(
			val snapshotTick: Long,
			val drainTick: Long,
			val change: PreconditionChange,
			val reason: String
		) : ReservationResult()
	}

	/**
	 * The first geometric failure of a request, machine-readable (Issue #1464, #1463 Q4).
	 *
	 * @property reason which impossibility class fired
	 * @property candidateIndex the candidate that hit it; `null` for a request-level class
	 * @property element the separator the class is about (the non-oriented endpoint, the rear-facing
	 *   signal); `null` when it is not known (an unconfigurable switch)
	 * @property alternatives the signals or exits facing the train, for a rear-facing start or end
	 * @property detail the English reason text, byte for byte the text the request reports
	 */
	data class GeometricFailure(
		val reason: GeometricReason,
		val candidateIndex: Int?,
		val element: String?,
		val alternatives: List<String>,
		val detail: String
	)

	/**
	 * A foreign switch claim of a blocked candidate (Issue #1464, #1463 Q4).
	 *
	 * @property held the switch's position at the scan
	 * @property required the position the candidate needs, known only when the committer met the claim
	 *   on this switch (`SwitchConfigOutcome.Locked`); `null` otherwise, so a claim on a switch already
	 *   in the needed position shows as a claim, not a position conflict
	 */
	data class ClaimedSwitchPosition(
		val held: RailSwitch.Conf,
		val required: RailSwitch.Conf?
	)

	/**
	 * One candidate route of a refused request and what held it (Issue #1269, Goal 9B demand 1):
	 * the "blocked by" part of [ReservationResult.AllPathsBlocked].
	 *
	 * The blockers are taken after the candidate's own rollback, so they show the network as other
	 * trains hold it. All of them must go before the candidate is reservable.
	 *
	 * @property candidateIndex Position of the candidate in the request's candidate list (the
	 *   order `RouteFinder` or the topology search gave), so a per-route view stays possible
	 * @property blockedBlocks Each block of the candidate that is neither free nor this train's,
	 *   with the train [BlockOwnerQuery.getBlockOwner] named for it at refusal time (`null`: no
	 *   train attributed)
	 * @property lockedSwitches Each switch of the candidate whose live claim belongs to another
	 *   train, with that train (a stale claim is left out: the next attempt reclaims it)
	 * @property lockedSwitchPositions The held and required position of each claim in
	 *   [lockedSwitches], same keys and order (Issue #1464)
	 */
	data class BlockedCandidate(
		val candidateIndex: Int,
		val blockedBlocks: Map<DynamicTrackBlock, String?>,
		val lockedSwitches: Map<DynamicRailSwitch, String>,
		val lockedSwitchPositions: Map<DynamicRailSwitch, ClaimedSwitchPosition> = emptyMap()
	) {
		/** The trains named by [blockedBlocks] and [lockedSwitches], in first-seen order. */
		val blockingTrains: Set<String>
			get() = (blockedBlocks.values.filterNotNull() + lockedSwitches.values).toCollection(linkedSetOf())
	}

	/**
	 * Find and reserve a free path from start to target separator.
	 *
	 * ## Endpoint precondition (Issues #1188, #1200)
	 *
	 * [start] and [target] must each be an [OrientedPathSeparator] — a semaphore or an InOut.
	 * Routes run signal-to-signal; a rail switch is interior track, never an endpoint. A request
	 * that fails this is rejected with [ReservationResult.GeometricallyImpossible], whose reason
	 * names the offending endpoint, before any block, switch or signal is touched.
	 *
	 * ## Contiguity precondition (Issue #893)
	 *
	 * [start] must be contiguous with the requesting train's current authority: it must bound
	 * one of the blocks the train holds in the [PathReservationRegistry] or physically occupies.
	 * A request that fails this is rejected with [ReservationResult.NonContiguousStart] before
	 * any path finding happens — reserving elsewhere would lock track the train cannot reach.
	 * A train with no footprint (still outside the network) is exempt; which layer guards that
	 * case is in the table at [ReservationResult.NonContiguousStart].
	 *
	 * ## Algorithm
	 *
	 * 1. Find the candidate paths: `RouteFinder` (cost-sorted) for an InOut-to-InOut request (Issue #597),
	 *    TopologyNavigator otherwise
	 * 2. For each path, extract the sequence of track blocks
	 * 3. Check if all blocks in path are FREE
	 * 4. If found, atomically reserve all blocks for the train
	 * 5. If reservation fails, rollback and try next path
	 * 6. If all paths blocked, return failure result
	 *
	 * ## Atomic Guarantee
	 *
	 * Partial failures are automatically rolled back:
	 * ```kotlin
	 * // If block3 is OCCUPIED, blocks 1-2 are released
	 * val result = service.reservePath("train1", inOut1, inOut2)
	 * // Either all blocks reserved, or none
	 * ```
	 *
	 * ## Multiple Paths
	 *
	 * If multiple paths exist (via switches), this method tries them in order
	 * until a free path is found. For an InOut-to-InOut request the order is `RouteFinder`'s
	 * cost order (cheapest first, Issue #597); otherwise it is TopologyNavigator's traversal order
	 * (typically shortest path first).
	 *
	 * @param trainId Unique identifier for the train (typically Train.toString())
	 * @param start Starting path separator (typically InOut or semaphore)
	 * @param target Target path separator to reach
	 * @param maxDepth Maximum search depth for path finding (default: [DEFAULT_MAX_PATH_DEPTH])
	 * @return ReservationResult indicating success or failure reason
	 */
	fun reservePath(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		maxDepth: Int = DEFAULT_MAX_PATH_DEPTH
	): ReservationResult

	/**
	 * [reservePath] for a request planned on an earlier snapshot (Issue #1465, SP3.10): the only kernel
	 * entry that takes a [PlannedRoute].
	 *
	 * It runs what [reservePath] runs (the route-request announcement and the stale-holding expiry), then,
	 * after the two non-oriented endpoint guards and before the contiguity guard, re-checks the plan
	 * against live state in this order: the origin is contiguous with the train, each planned section is
	 * free or the train's own, each planned switch carries no live foreign claim and no lock in another
	 * position that the commit would not take back. The first unmet condition answers
	 * [ReservationResult.PreconditionChanged] with the plan's ticks; nothing is touched. Otherwise only
	 * the planned section sequence is a candidate: if it is not among the live candidates of
	 * ([start], [target]) the answer is a [ReservationResult.PreconditionChanged] of kind
	 * [PreconditionChangeKind.ROUTE]; it never falls back to another route. The steps after the re-check
	 * still refuse on what they guard, with their own results.
	 *
	 * @param trainId the requesting train
	 * @param start the route origin
	 * @param target the route target
	 * @param planned the plan, resolved to live elements
	 */
	fun reservePlannedPath(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator,
		planned: PlannedRoute
	): ReservationResult

	/**
	 * Whether this service currently owns at least one semaphore recorded as cleared for
	 * [trainId] -- a proceed aspect [trainId] obtained through [reservePath] that [releasePath]
	 * (or [resetSemaphoresForReleasedBlocks]) has not yet returned to
	 * [cz.vutbr.fit.interlockSim.objects.cells.Signal.STOP].
	 *
	 * ## Why this exists (Issue #893, task A7)
	 *
	 * [releasePath] resets a train's cleared signals even when it has zero blocks left to give
	 * back -- a train can legitimately reach that state after a partial release reclaimed its
	 * un-travelled tail (tasks A3/A4), leaving it holding no blocks but still governed by an
	 * earlier cleared START signal. [releasePath]'s own return value (the released block list)
	 * cannot report that: the signal-clearing side effect and the block list are independent.
	 * [cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort.releaseRoute] calls this
	 * BEFORE [releasePath] -- which purges the bookkeeping this reads as part of its own reset --
	 * so a signals-only release can be reported truthfully instead of being masked as "nothing
	 * happened".
	 *
	 * @param trainId The train to check.
	 * @return `true` if this service currently owns at least one cleared semaphore for [trainId].
	 * @since Issue #893 (phase alpha, task A7)
	 */
	fun hasClearedSignals(trainId: String): Boolean

	/**
	 * Record that [semaphore] now shows a proceed aspect on [trainId]'s behalf via an EXTERNAL
	 * clearing path -- i.e. a caller outside this service's own [reservePath] wrote the aspect
	 * directly -- so [releasePath], [hasClearedSignals], and [resetSemaphoresForReleasedBlocks]
	 * see it exactly as though [reservePath] itself had cleared it.
	 *
	 * ## Why this exists (Issue #893, task A6 -- G6 single signal ledger)
	 *
	 * Before this method, only [reservePath]'s own internal recording populated this service's
	 * cleared-signal ledger. Any OTHER code path that lit a semaphore directly --
	 * the block-list `requestRoute` of the four-condition interlocking facade chief among them
	 * (deleted by Issue #1460; the caller left is
	 * [cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort.setSignalAspect]) -- left this
	 * service's ledger blind to it, so a release
	 * routed through this service (the `OrphanReservationSweeper`, via
	 * [cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort.releaseRoute]) never reset a
	 * facade-granted entry signal: it stayed lit forever after a sweep. This method closes that
	 * hole by giving external callers a SUPPORTED way to register their write with the single
	 * ledger this service already maintains, instead of each caller inventing its own parallel
	 * bookkeeping.
	 *
	 * Delegates to the exact same recording [reservePath] uses internally, so the "is it
	 * actually lit as a result of this call?" filter and last-writer-wins ownership semantics
	 * are IDENTICAL: a write that leaves [semaphore] at
	 * [cz.vutbr.fit.interlockSim.objects.cells.Signal.STOP] (or a constant semaphore's no-op
	 * write) records nothing, and a semaphore already owned by a different train under this
	 * service is simply reassigned to [trainId]: the service's own per-semaphore ledger records the
	 * last writer. This differs from block ownership, where
	 * [PathReservationRegistry.registerAtomic] rejects a block owned by another train.
	 *
	 * @param trainId The train the write was made on behalf of.
	 * @param semaphore The semaphore that was just written by the external caller.
	 * @since Issue #893 (phase alpha, task A6)
	 */
	fun recordExternalClearedSemaphore(
		trainId: String,
		semaphore: DynamicRailSemaphore
	)

	/**
	 * Check if a path is currently available (all blocks FREE).
	 *
	 * This is a read-only operation that does NOT reserve the path.
	 *
	 * ## Use Cases
	 *
	 * - Preview availability before committing to reservation
	 * - UI indicators (show available routes)
	 * - Network validation (check connectivity)
	 *
	 * @param start Starting path separator
	 * @param target Target path separator
	 * @param maxDepth Maximum search depth for path finding (default: [DEFAULT_MAX_PATH_DEPTH])
	 * @return true if at least one free path exists, false otherwise
	 * @throws cz.vutbr.fit.interlockSim.exceptions.RouteSearchBudgetExceededException when the route search
	 *   ran over its node budget, so the availability is unknown (Issue #1466: fail fast, never "blocked")
	 */
	fun isPathAvailable(
		start: PathSeparator,
		target: PathSeparator,
		maxDepth: Int = DEFAULT_MAX_PATH_DEPTH
	): Boolean

	/**
	 * Get all blocks currently reserved by a train.
	 *
	 * @param trainId Unique identifier for the train
	 * @return List of blocks reserved by this train (empty if no reservations)
	 */
	fun getReservedBlocks(trainId: String): List<DynamicTrackBlock>

	/**
	 * Get all blocks currently physically occupied by a train.
	 *
	 * This is a subset of [getReservedBlocks]: every occupied block is also reserved for
	 * the occupying train, but a train may hold additional blocks that are reserved-but-not-yet-occupied
	 * (the cleared path ahead of it).
	 *
	 * @param trainId Unique identifier for the train
	 * @return List of blocks currently occupied by this train (empty if none)
	 */
	fun getOccupiedBlocks(trainId: String): List<DynamicTrackBlock>

	/**
	 * Find and reserve path from separator to any next semaphore via specific track section.
	 *
	 * This method navigates from the starting separator through the given track section
	 * to find ALL reachable semaphores. If the network has switches creating multiple routes,
	 * it tries to reserve a path to each semaphore until one succeeds.
	 *
	 * ## Endpoint precondition (Issue #1188)
	 *
	 * [start] must be an [OrientedPathSeparator], exactly as for [reservePath]. A non-oriented
	 * start (a switch) is refused by the per-semaphore attempts; the scan still enumerates the
	 * reachable semaphores and the final [ReservationResult] is the request-level
	 * [ReservationResult.GeometricallyImpossible].
	 *
	 * ## Algorithm
	 *
	 * 1. Find ALL semaphores reachable from `start` via `next` track section
	 * 2. For each semaphore, attempt `reservePath(trainId, start, semaphore)`
	 * 3. Return Success on first successful reservation
	 * 4. Return last failure result if all attempts fail
	 *
	 * ## Use Case: Train Entry (InOutWorker)
	 *
	 * When a train enters the network via an InOut point:
	 * ```kotlin
	 * val next = navigator.getNextTrackSection(inOut, null)  // First section after InOut
	 * val result = service.reservePathToAnyNextSemaphore("train1", inOut, next)
	 * when (result) {
	 *     is Success -> // Train can enter, path reserved
	 *     is NoPathExists -> // No semaphore found in this direction
	 *     is AllPathsBlocked -> // Semaphore found but path occupied
	 *     is Conflict -> // Reservation conflict (should not happen)
	 * }
	 * ```
	 *
	 * ## Multiple Path Handling
	 *
	 * If the railway network has switches creating multiple routes to different semaphores,
	 * this method will try each route in order. The first free path is reserved, using the
	 * same multi-path fallback logic and candidate order as `reservePath()`.
	 *
	 * @param trainId Unique identifier for the train
	 * @param start Starting path separator (typically InOut)
	 * @param next First track section after the start (direction to search)
	 * @return ReservationResult indicating success or failure reason
	 * @see reservePath
	 * @see isPathToAnyNextSemaphoreAvailable
	 */
	fun reservePathToAnyNextSemaphore(
		trainId: String,
		start: DynamicPathSeparator,
		next: TrackSection
	): ReservationResult

	/**
	 * Find and reserve path from oriented separator to any next semaphore.
	 *
	 * This method is similar to `reservePathToAnyNextSemaphore()` but works with
	 * oriented separators (e.g., semaphores) that have a defined direction.
	 * It automatically determines the next track section based on the orientation.
	 *
	 * ## Algorithm
	 *
	 * 1. Determine `next` track section based on `start` orientation
	 * 2. Find ALL semaphores reachable from `start` via `next` track section
	 * 3. For each semaphore, attempt ` reservePath(trainId, start, semaphore)`
	 * 4. Return Success on first successful reservation
	 * 5. Return last failure result if all attempts fail
	 *
	 * ## Use Case: Semaphore Forward Path
	 *
	 * When a train approaches a semaphore and needs a forward path:
	 * ```kotlin
	 * val result = service.reservePathToAnyNextSemaphore("train1", semaphore)
	 * when (result) {
	 *     is Success -> // Train can proceed, path reserved
	 *     is NoPathExists -> // No semaphore found in this direction
	 *     is AllPathsBlocked -> // Semaphore found but path occupied
	 *     is Conflict -> // Reservation conflict (should not happen)
	 * }
	 * ```
	 * ## Automatic Next Section Discovery
	 *
	 * This method automatically finds the next track section based on the orientation
	 * of the starting separator. It uses [OrientedPathSeparator.direction] to determine
	 * the forward segment, then queries the graph for the track section connected to that
	 * segment. This ensures path discovery follows the separator's intended direction.
	 *
	 * This simplifies usage for oriented elements like semaphores, where the direction
	 * is inherent to the element itself.
	 *
	 * @param trainId Unique identifier for the train
	 * @param start Starting oriented path separator (typically a semaphore)
	 * @return ReservationResult indicating success or failure reason
	 * @see reservePath
	 * @see isPathToAnyNextSemaphoreAvailable
	 */
	fun reservePathToAnyNextSemaphore(
		trainId: String,
		start: OrientedPathSeparator
	): ReservationResult

	/**
	 * Find the next reservation target one section ahead of [start] — the read-only
	 * twin of [reservePathToAnyNextSemaphore]: it returns the separator that the
	 * reserving overload would reserve to (the first FREE candidate), **without
	 * reserving anything**.
	 *
	 * Since Issue #970 this is the first available element of
	 * [ReservationTargetQuery.findReservationTargetCandidates]: the dispatch shell
	 * ([cz.vutbr.fit.interlockSim.sim.ShuntingLoop]) publishes that candidate list and the
	 * [cz.vutbr.fit.interlockSim.sim.Dispatcher] chooses the `to` of its from→to
	 * [cz.vutbr.fit.interlockSim.command.HighLevelCommand.ReservePath] from it
	 * ([cz.vutbr.fit.interlockSim.sim.ReservationTargetPolicy]); the shell then applies the
	 * decision with [reservePath]. This single-pick form stays for callers that need only the
	 * pick. The target is a semaphore, or the destination
	 * [cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut] for the final section
	 * (InOuts are always valid terminal targets — see `findNextSemaphoresVia`).
	 *
	 * Selection mirrors [reservePathToAnyNextSemaphore]: determine the forward track
	 * section from [start]'s orientation, enumerate reachable separators via that
	 * section (InOuts prioritized over semaphores), and return the first with an available
	 * route through that section. `null` when no FREE next separator
	 * exists — the caller then emits [cz.vutbr.fit.interlockSim.command.HighLevelCommand.NoOp]
	 * and the train waits, matching the prior `AllPathsBlocked` outcome.
	 *
	 * Only a route that leaves through the forward section and ends facing the train (an InOut target is
	 * exempt) counts, so a free way that bypasses that section, for example on a loop, makes no target
	 * available (Issue #1922). Still, `available` does not guarantee that the reserving overload reserves
	 * exactly that route: a two-sided InOut start, or the pick ordering on a loop, can make it reserve
	 * another route first, which the via then rejects and rolls back before the next offered target (the
	 * bypass check in `DefaultPathReservationService`).
	 *
	 * The owner-aware [findNextReservationTarget] with two parameters may return a target
	 * whose path includes blocks the reserving train already owns; this overload keeps the
	 * original FREE-only behavior (a `null` owner) and the original JVM method descriptor,
	 * so callers compiled against the one-argument method keep linking (Issue #1060 review).
	 *
	 * @param start Starting oriented path separator (typically a semaphore).
	 * @return The first FREE next separator toward which a path can be reserved, or
	 *   `null` if none is free.
	 * @see reservePathToAnyNextSemaphore
	 * @see isPathAvailable
	 * @see ReservationTargetQuery.findReservationTargetCandidates
	 * @since Issue #729 (SP0.7 — Goal 10)
	 */
	fun findNextReservationTarget(start: OrientedPathSeparator): DynamicPathSeparator? =
		findNextReservationTarget(start, null)

	/**
	 * [findNextReservationTarget] for a train that would reserve the path itself: a block
	 * owned by [ownerTrainId] counts as available, the way [reservePath] treats it. Needed
	 * to extend a route that ends at a signal facing away from the train — the extension
	 * leads back over the blocks the train already holds (Issue #1060). With a `null`
	 * [ownerTrainId] only FREE blocks count.
	 *
	 * @param start Starting oriented path separator (typically a semaphore).
	 * @param ownerTrainId The train that would reserve the path, or `null` for a FREE-only search.
	 * @return The first available next separator toward which a path can be reserved — its
	 *   path may include blocks [ownerTrainId] already owns — or `null` if none is available.
	 * @see reservePathToAnyNextSemaphore
	 * @see isPathAvailable
	 * @since Issue #1060; added as a compatibility-preserving overload (Issue #1060 review)
	 */
	fun findNextReservationTarget(
		start: OrientedPathSeparator,
		ownerTrainId: String?
	): DynamicPathSeparator?

	/**
	 * Check if a path from separator to any next semaphore is currently available.
	 *
	 * This is a read-only operation that does NOT reserve the path. It's used as a
	 * polling condition in InOutWorker to wait until a path becomes free.
	 *
	 * ## Algorithm
	 *
	 * 1. If `next` is null, return false (no direction to search)
	 * 2. Find ALL semaphores reachable from `start` via `next` track section
	 * 3. For each semaphore, look for a route through `next` that ends facing the train (an InOut target is
	 *    exempt) and has all
	 *    blocks FREE (Issue #1922)
	 * 4. Return true if ANY semaphore has a free path, false otherwise
	 *
	 * ## Use Case: kDisco Condition Polling
	 *
	 * ```kotlin
	 * private val pathFree = Condition {
	 *     service.isPathToAnyNextSemaphoreAvailable(inOut, next)
	 * }
	 * waitUntil(pathFree)  // Wait until path becomes free
	 * ```
	 *
	 * Fails fast over budget (Issue #1466): an over-budget route search throws out of the condition, so
	 * the waiting process fails and the run ends as a process failure (Issue #1112) instead of waiting
	 * forever.
	 *
	 * ## Null Handling
	 *
	 * Unlike `reservePathToAnyNextSemaphore()`, this method accepts nullable `next`:
	 * - `next == null` → returns false (no direction to search)
	 * - This matches the pattern from the working tag where null next → no path
	 *
	 * @param start Starting path separator
	 * @param next First track section after start (null if none exists)
	 * @return true if a route through [next] that ends facing the train has all blocks FREE, false otherwise
	 * @throws cz.vutbr.fit.interlockSim.exceptions.RouteSearchBudgetExceededException when a route search
	 *   to a next target ran over its node budget, so the availability is unknown (Issue #1466)
	 * @see isPathAvailable
	 * @see reservePathToAnyNextSemaphore
	 */
	fun isPathToAnyNextSemaphoreAvailable(
		start: PathSeparator,
		next: TrackSection?
	): Boolean

	/**
	 * Find and reserve path from separator to ANY available target.
	 *
	 * Discovers all potential targets (semaphores and InOuts) and tries each
	 * until a successful reservation is made. Returns the first successful path.
	 *
	 * ## Algorithm
	 *
	 * 1. Discover all potential targets (InOuts and semaphores) from the context
	 * 2. For each target, attempt `reservePath(trainId, start, target)`
	 * 3. Return Success with first available path
	 * 4. If all targets fail, return `NoPathExists` when there was no target at all; else a permanent
	 *    class only when every target was refused permanently, `AllPathsBlocked` when at least one
	 *    target was merely blocked (Issue #1401, the gate `reservePathToAnyNextSemaphore` applies)
	 *
	 * ## Use Case: Dispatcher Logic (ShuntingLoop)
	 *
	 * When a train approaches a semaphore and needs a forward path:
	 * ```kotlin
	 * val result = service.reservePathToAny("train1", semaphore)
	 * when (result) {
	 *     is Success -> // Train can proceed, path reserved
	 *     is NoPathExists -> // No available targets
	 *     is AllPathsBlocked -> // Targets exist but all blocked
	 *     is Conflict -> // Reservation conflict (should not happen)
	 * }
	 * ```
	 *
	 * ## Target Discovery
	 *
	 * Targets are discovered automatically: every InOut and every oriented semaphore except the start,
	 * in the priority order given by `ReservationTargetDiscovery.reservePathToAnyTargets`, whose KDoc
	 * carries the ordering rationale.
	 *
	 * ## Endpoint precondition (Issue #1188)
	 *
	 * [start] must be an [OrientedPathSeparator], exactly as for [reservePath]. A non-oriented
	 * start (a switch) is rejected once, up front, with
	 * [ReservationResult.GeometricallyImpossible] — no target is attempted.
	 *
	 * ## Blocked-by result
	 *
	 * When the last target was blocked, a [ReservationResult.AllPathsBlocked] result is that target's
	 * [reservePath] result as it is, so its `attemptedPaths` is that target's candidate count and its
	 * `blockedBy` describes only that target's candidates (indices relative to that target). When a blocked target is followed by permanently refused ones, the
	 * permanence gate (Issue #1401) reports `AllPathsBlocked` with the target count and an empty
	 * `blockedBy`.
	 *
	 * @param trainId Unique identifier for the train
	 * @param start Starting path separator (typically a semaphore)
	 * @return ReservationResult indicating success or failure reason
	 * @see reservePath
	 */
	fun reservePathToAny(
		trainId: String,
		start: DynamicPathSeparator
	): ReservationResult

	/**
	 * Unregister all block reservations for a train.
	 *
	 * Removes all blocks owned by the specified train from the registry,
	 * freeing them for subsequent trains. This is called when a train
	 * completes its journey and reaches its destination.
	 *
	 * Beyond registry removal, this is a full route release with the same ordering invariants as
	 * [releasePath]: the train's cleared signals return to STOP first, blocks still physically
	 * RESERVED but never entered (an abandoned forward extension or reversal tail) are cancelled
	 * back to FREE, and route switches are unlocked only after their blocks are free — so a
	 * completed journey leaves no orphan RESERVED blocks, standing proceed aspects, or stale
	 * switch locks behind (Issue #893 review, F1/F2).
	 *
	 * ## Use Case
	 *
	 * Called by train cleanup when journey completes:
	 * ```kotlin
	 * pathService.unregister("train1")
	 * ```
	 *
	 * @param trainId The train identifier to unregister
	 * @return List of blocks that were released
	 */
	fun unregister(trainId: String): List<DynamicTrackBlock>

	/**
	 * Unregister a single block for a train.
	 *
	 * Removes the block from registry mappings if it is FREE (no occupant).
	 * This is called automatically when a train's Tail leaves a block, ensuring
	 * blocks are cleaned up as soon as they become available for subsequent trains.
	 *
	 * On a successful release this also calls [resetSemaphoresForReleasedBlocks] for the single
	 * released [block], returning any semaphore this service recorded as cleared for [trainId] and
	 * governing it back to [cz.vutbr.fit.interlockSim.objects.cells.Signal.STOP]. This is the
	 * bookkeeping safety net for the tail-clearance path: head passage
	 * ([cz.vutbr.fit.interlockSim.sim.Train]'s `semaphoreAction`) already drops the aspect a train
	 * physically read on the way through, but does not purge the `ClearedSignalLedger`
	 * bookkeeping, and cannot reach a governing semaphore the front never
	 * read. Safe by construction for this per-block call site: every boundary of a released block
	 * is behind the train's head by definition, so the reset can never drop a signal the train
	 * still needs ahead of it. A refused release (block not owned by [trainId], or not FREE) returns
	 * `false` before the reset and changes no signal.
	 *
	 * ## Use Case
	 *
	 * Called by Train's Tail process after calling block.leave():
	 * ```kotlin
	 * current.leave(this@Train)
	 * pathService.unregisterBlock(trainId, current)
	 * ```
	 *
	 * @param trainId The train identifier
	 * @param block The block to unregister
	 * @return true if block was unregistered, false if block is still occupied or not owned
	 * @since Issue #893 (phase alpha, task A4) -- added the [resetSemaphoresForReleasedBlocks] call
	 */
	fun unregisterBlock(
		trainId: String,
		block: DynamicTrackBlock
	): Boolean

	/**
	 * [unregisterBlock] without its signal reset: removes a FREE [block] from [trainId]'s registration
	 * and publishes the same release event, so every event-driven count (metrics, temporal conflict
	 * and collision detection) drops the block too.
	 *
	 * For a caller that has already set the block's governing signals to STOP itself and must finish a
	 * release whose [unregisterBlock] failed after the block became FREE — the partial tail release
	 * (Issue #1067, PR #1068 review). Leaving such a block registered would hide it from the dispatcher
	 * and keep the train's route from being trimmed.
	 *
	 * @return true if the block was unregistered, false if it is still occupied, not FREE, or not owned
	 * @since Issue #1067
	 */
	fun dropFreedBlock(
		trainId: String,
		block: DynamicTrackBlock
	): Boolean

	/**
	 * Reset (to [cz.vutbr.fit.interlockSim.objects.cells.Signal.STOP]) every semaphore this service
	 * recorded as cleared for [trainId] that governs one of [blocks]: a semaphore that is an
	 * `ends()` member of the block, the block's `reservedFrom` when that is itself a semaphore, or
	 * the `inSemaphore` of an InOut that is either an `ends()` member of the block or the block's
	 * `reservedFrom`.
	 *
	 * ## Why more than one source
	 *
	 * `reservePath`'s atomic reservation step sets every reserved block's `reservedFrom` to the
	 * ROUTE-START separator, not to the separator locally adjacent to that particular block. So for
	 * a multi-block route, only the first block's `reservedFrom` is genuinely next to it -- every
	 * later block's `reservedFrom` still points at the far-away start:
	 * - The `ends()` source recovers the correct INTERMEDIATE semaphore for those later blocks: it
	 *   is a structural property of the block (the separators that bound it), so it is always
	 *   genuinely adjacent, regardless of the `reservedFrom` behaviour above.
	 * - The `reservedFrom` source recovers the START separator itself -- including the InOut case,
	 *   where every block in the route (again due to the behaviour above) still carries the route's
	 *   origin InOut in `reservedFrom`, letting a release reach that InOut's `inSemaphore` even when
	 *   the InOut itself borders only the very first block (typically the one still retained and
	 *   occupied, not part of what is being released).
	 *
	 * ## Ownership
	 *
	 * Reuses the same last-writer-wins ownership tracking as [releasePath]/[unregister]: a semaphore
	 * since re-cleared for a different train is left alone.
	 *
	 * ## Use Case
	 *
	 * A dispatcher reclaiming the un-travelled tail of a stalled reservation: call this once over the
	 * tail's blocks BEFORE freeing them with [releaseBlock] (while their `reservedFrom` is still set),
	 * so no released block is left reachable through a signal still showing proceed.
	 *
	 * ## Proven-safe scope
	 *
	 * This is proven safe for **suffix / rearmost releases on a non-revisiting route**: the
	 * un-travelled tail of a route the train will never traverse again. It is NOT proven safe for
	 * an arbitrary mid-route subset of [blocks] -- the semaphore governing a released block can also
	 * be the one a DIFFERENT, still-reserved downstream block on the same route depends on (e.g. an
	 * intermediate boundary shared with a block further along the route that remains reserved). A
	 * route that loops back and becomes adjacent to a released block again has the same exposure:
	 * the semaphore this call resets may be the one that governs re-entry into the loop.
	 *
	 * The failure direction is always fail-safe, never fail-unsafe:
	 * [cz.vutbr.fit.interlockSim.objects.cells.Signal.STOP] authorises nothing, so the worst outcome
	 * of an over-eager reset outside the proven-safe scope above is a train stalled behind a signal
	 * it still needed -- never a train permitted to move where it should not be.
	 *
	 * @param trainId The train the released [blocks] belonged to.
	 * @param blocks The blocks being released -- a full route, or an un-travelled tail of one.
	 * @since Issue #893 (phase alpha, task A3)
	 */
	fun resetSemaphoresForReleasedBlocks(
		trainId: String,
		blocks: Collection<DynamicTrackBlock>
	)

	/**
	 * Subscribe an external agent to block occupancy/release events.
	 *
	 * Events are emitted whenever a block's reservation or occupancy state changes.
	 */
	fun addBlockOccupancyListener(listener: BlockOccupancyListener)

	/**
	 * Unsubscribe a previously registered external agent.
	 */
	fun removeBlockOccupancyListener(listener: BlockOccupancyListener)
}
