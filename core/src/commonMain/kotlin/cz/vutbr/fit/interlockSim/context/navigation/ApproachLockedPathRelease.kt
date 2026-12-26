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
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock

/**
 * Outcome of [ApproachLockedPathRelease.releasePathDetailed].
 *
 * @property released blocks that were freed and dropped from the registry. In the partial
 *   branch these are the blocks that left the registry, including one whose drop threw in a step
 *   after the ownership drop: that block is FREE and unowned, and `RouteReleaser.dropFreedBlock`
 *   still clears its deferral entry and emits its `BlockReleased` (Issue #1623). No contained
 *   failure leaves a block FREE and still registered: `cancelPathSetup` makes the block FREE before
 *   it can throw, and the registry drops the ownership before any step that can throw. A block whose
 *   cancel fails before its state change stays RESERVED and registered, is reported neither here nor
 *   in [deferred], and the next release or expiry retries it. The unconditional branch reports every
 *   block of the route, successes and failures alike.
 * @property deferred blocks kept RESERVED and registered -- by approach locking, because the
 *   train occupies them, or because the deferral window is still open; non-empty means the
 *   release is not complete: a refused release (Issue #1242) lists the whole route, an
 *   approach-lock deferral lists the blocks it kept, a partial release lists the blocks it kept
 *   back. A repeated call frees a kept block only after the train has left it or its booking
 *   window has closed, so retrying while the train stands on it changes nothing
 * @property signalsReset how many signals this call changed from a proceed aspect to STOP (Issue #1476):
 *   `0` for a refused release (Issue #1242), which resets nothing, and for a retry whose signals already
 *   read STOP. Report-only: no caller's release decision reads it. The interface default of
 *   [ApproachLockedPathRelease.releasePathDetailed] reports `0`.
 * @property refused `true` only for the refused release (Issue #1242, #1258): the PathInfo cannot be cut even
 *   right after the blocks the train stands on, so nothing changed and a repeat changes nothing until the
 *   train moves. An approach-lock deferral and a partial release also list [deferred] blocks, but a repeat
 *   helps them, so they are `false`.
 * @property refusedAt the separator a refused release cannot cut the route at -- the switch or rear-facing
 *   semaphore right after the occupied head (Issue #1258); `null` unless [refused], and `null` when the head
 *   has no unambiguous end on the PathInfo.
 * @since Issue #1050
 */
data class PathRelease(
	val released: List<DynamicTrackBlock>,
	val deferred: List<DynamicTrackBlock>,
	val signalsReset: Int = 0,
	val refused: Boolean = false,
	val refusedAt: DynamicPathSeparator? = null
) {
	/**
	 * Whether this call changed railway state (Issue #1476): it freed a block or set a signal to STOP. The
	 * counted automatics of #1475 count an act on the first call of its episode that did; a [deferred]
	 * list alone is no change.
	 */
	val changedState: Boolean get() = released.isNotEmpty() || signalsReset > 0
}

/**
 * What [PathReservationService.releaseRouteChain] found for the route id it was given (Issue #1469 PR-B,
 * ruling R3.1).
 *
 * @since Issue #1469
 */
enum class RouteChainState {
	/** The route is live and no route of its chain is entered: the release ran (freed, deferred or refused). */
	LIVE,

	/** No live route has that id (never issued, freed or withdrawn): nothing changed. */
	UNKNOWN_ROUTE,

	/** A route of the chain is entered: the kernel never releases it by id, so nothing changed. */
	ENTERED
}

/**
 * Outcome of [PathReservationService.releaseRouteChain] (Issue #1469 PR-B, ruling R3.1): the release of a
 * route and of every later route of the same train, as one unit.
 *
 * @property state whether the route was live, unknown or entered; only [RouteChainState.LIVE] can change state
 * @property chainIds the ids of the chain, the given route first, in chain order; empty for
 *   [RouteChainState.UNKNOWN_ROUTE]
 * @property release what the call freed, kept or refused: [PathRelease.released] lists the chain blocks
 *   whose drop succeeded, so a blocked drop (its WARN is logged) makes it a subset of the chain -- a
 *   block whose registry ownership was already removed when the failure hit counts as released even
 *   though its event failed, and a block still owned is reported in neither list. [PathRelease.refused]
 *   is `true` when the PathInfo cannot be cut back to the route's start ([PathRelease.refusedAt]); empty
 *   lists for an unknown or entered route
 * @property trainId the owner of the route; `null` for [RouteChainState.UNKNOWN_ROUTE]
 * @since Issue #1469
 */
data class RouteChainRelease(
	val state: RouteChainState,
	val chainIds: List<Long>,
	val release: PathRelease,
	val trainId: String? = null
)

/**
 * The approach-locked whole-route release, split out of [PathReservationService] to keep that
 * interface within the detekt function budget (Issue #1050). Also carries [releasePath] itself
 * (moved here from [PathReservationService] in the same review round): a `fun interface` may add
 * as many default (non-abstract) members as it likes, so [releasePath] stays the sole abstract
 * member here and [releasePathDetailed] can default in terms of it, giving every implementation a
 * working (if unconditional) [releasePathDetailed] for free instead of forcing every implementer
 * to add it by hand.
 *
 * @since Issue #1050
 */
fun interface ApproachLockedPathRelease {
	/**
	 * Release all blocks reserved by a train.
	 *
	 * This operation is idempotent - calling it multiple times for the same train
	 * is safe (subsequent calls do nothing).
	 *
	 * ## State Changes
	 *
	 * For each block owned by the train:
	 * - Block state transitions from RESERVED to FREE
	 * - `DynamicTrackBlock.trainName` set to null
	 * - Ownership removed from registry
	 *
	 * Signals first, always: every semaphore the reservation service recorded as cleared for [trainId] is
	 * returned to STOP BEFORE any of its blocks becomes available — a block must never become
	 * reserveable while the aspect authorising entry to it still shows proceed. This reset runs
	 * even when the train owns no blocks (a partial release may have reclaimed them earlier),
	 * which is why [PathReservationService.hasClearedSignals] exists.
	 *
	 * ## Use Cases
	 *
	 * - Train completes journey (exits network)
	 * - Train cancels path before entering
	 * - Simulation cleanup/reset
	 *
	 * @param trainId Unique identifier for the train
	 * @return List of blocks that were released (empty if train had no reservations)
	 */
	fun releasePath(trainId: String): List<DynamicTrackBlock>

	/**
	 * `releasePath` with approach locking, reporting what it kept back (Issue #1050). Plain
	 * `releasePath` stays unconditional and is used by tests only; the production release goes through
	 * here. This KDoc is the single home of the approach-lock contract; the time window it relies on
	 * is documented at `RouteReleaser.approachLockDeferredUntil`.
	 *
	 * A RESERVED, unoccupied block whose governing signal shows a proceed aspect may have a train
	 * committed to it: `Train.Front` reads the aspect, moves, and books the block only after
	 * `hold(1.0)`. Freeing it inside that second kills the train's process at `enter`. Such a
	 * block is therefore **kept reserved and registered** (its signals drop to STOP) and reported
	 * in [PathRelease.deferred]. The caller retries: the retry frees the block once the booking
	 * window has certainly closed -- the train has either booked it, in which case it stays
	 * occupied and registered until the train leaves, or lost interest, the signal reading STOP.
	 * A deferral is therefore time-based as well as signal-based, so no caller cadence (a second
	 * `cancel_route` in the same emission batch, whose sim clock never advanced) can free a block
	 * mid-booking.
	 *
	 * Once the deferred train books its block it occupies track again, so any later partial
	 * release of that route goes through the occupying-train arm of the sweeper (the Issue
	 * #1025 approach lock on tail releases) -- the two mechanisms hand over exactly there.
	 *
	 * Caveat: only signals recorded in the `ClearedSignalLedger` are
	 * reset to STOP. A proceed aspect that reached the boundary semaphore outside the ledger
	 * keeps authorising entry, so every retry defers again until some other cause clears it.
	 * Every aspect writer in production records into the ledger today.
	 *
	 * The default here is a plain, unconditional wrap of [releasePath] (no deferral) --
	 * [DefaultPathReservationService] delegates it to `RouteReleaser.releasePathDetailed`, the real
	 * approach-locked logic; any other implementation gets a safe, non-deferring fallback instead of a
	 * forced abstract member (Copilot review round, PR #1080).
	 *
	 * @since Issue #1050
	 */
	fun releasePathDetailed(trainId: String): PathRelease = PathRelease(releasePath(trainId), emptyList())

	/**
	 * Release route [routeId] and every later route of the same train as one unit (Issue #1469 PR-B, ruling
	 * R3.1; ADR part 2 §2.4 cancel chain). Runs on the simulation thread at the commit.
	 *
	 * In this order, each step that changes nothing returning before any change:
	 * 1. an id with no live route gives [RouteChainState.UNKNOWN_ROUTE];
	 * 2. the chain is the route, then the route that starts where the previous one ends, repeated;
	 * 3. a chain with an entered route gives [RouteChainState.ENTERED] (the kernel never releases an entered
	 *    route by id);
	 * 4. unless the chain is the whole holding, the stored PathInfo must be cut back to exactly the route's
	 *    start; when it cannot, the release is refused ([PathRelease.refused]) and nothing changes;
	 * 5. the chain's signals go to STOP, newest route first (for the whole holding, then the train's other
	 *    recorded signals); when a chain block is approach-locked or inside its
	 *    booking window, the whole chain is deferred;
	 * 6. otherwise every chain block is freed and the PathInfo cut back to the route's start.
	 *
	 * The signals of the routes the train keeps are never touched. When the chain is the whole holding, every
	 * other signal still recorded as cleared for the train goes to STOP too (after the chain's), as in
	 * [releasePathDetailed]. Its production caller is `DefaultNetworkActuatorPort.releaseRouteById`.
	 *
	 * A default member here rather than an abstract one on [PathReservationService], whose interface is at its
	 * detekt function budget (the reason this interface exists). The default throws:
	 * [DefaultPathReservationService] delegates to `RouteReleaser.releaseRouteChain`, the real logic.
	 *
	 * @throws UnsupportedOperationException from the default implementation.
	 * @since Issue #1469
	 */
	fun releaseRouteChain(routeId: Long): RouteChainRelease =
		throw UnsupportedOperationException("releaseRouteChain is not supported by this service")

	/**
	 * Remember the dispatcher's by-train cancel of [trainId] that [releasePathDetailed] just deferred, so the kernel
	 * completes it by itself (Issue #1664, the time release -- *časové rušení závěru* -- under approach locking).
	 * Only the command executor registers, after a deferred `ReleaseTrainRoutes`; the sweeper's and the expiry's
	 * deferrals keep their own retries.
	 *
	 * The completion runs at the start of the next expiry call after the booking window has ended: it runs the same
	 * detailed release again, so the window and the approach-lock check are unchanged, and it frees the head under
	 * [author] (ADR row C7), never as a counted automatic. A route granted to the train after the deferral (recorded
	 * at the grant, so freeing it again does not revive the cancel), or a deferred block the train has entered, voids
	 * it; a re-issued cancel of a pending one keeps the first entry, unless a grant superseded it (then it replaces it).
	 *
	 * The entry waits only for the blocks the train has not entered; the occupied head the release keeps leaves with
	 * the train, so a train that keeps nothing else registers nothing.
	 *
	 * @return `true` when a new entry was made; `false` when the train holds no block it has not entered, or an entry
	 *   is already pending. The default remembers nothing.
	 * @since Issue #1664
	 */
	fun rememberDeferredTrainCancel(
		trainId: String,
		author: ActionAuthor?
	): Boolean = false

	/**
	 * [rememberDeferredTrainCancel] for a cancel by route id ([releaseRouteChain]; `ReleaseRoute`, `EmergencyCancel`):
	 * the completion releases the chain of [routeId] again.
	 *
	 * @return `true` when a new entry was made; `false` for a route that is not live or a train with an entry
	 *   already pending. The default remembers nothing.
	 * @since Issue #1664
	 */
	fun rememberDeferredRouteCancel(
		routeId: Long,
		author: ActionAuthor?
	): Boolean = false

	/**
	 * Every deferred cancel the kernel has completed by itself so far, in completion order (Issue #1664): a read-only
	 * record of the time releases, each with the author of the cancel it finished. The default has none.
	 *
	 * @since Issue #1664
	 */
	fun completedDeferredCancels(): List<CompletedDeferredCancel> = emptyList()
}
