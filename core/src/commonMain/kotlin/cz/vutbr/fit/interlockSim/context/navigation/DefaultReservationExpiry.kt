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

import cz.vutbr.fit.interlockSim.sim.emitCustomGuarded
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.math.round

/**
 * The kernel-side reservation expiry policy (Issue #1174, absorbs #975; phase 2 Issue #1220). Every
 * release goes through [RouteReleaser.releasePathDetailed] — never [PathReservationService.releasePath]
 * or a raw registry removal — so it is the one `cancel_route` and the orphan sweeper use: signals
 * reset to STOP first, blocks cancelled, switches unlocked and unregistered, the PathInfo trimmed or
 * removed, one `BlockReleased` per block. Blocks a train stands on are never released.
 *
 * **Phase 1: the un-entered route.** Every holding [PathReservationRegistry.expiredHoldings] reports
 * — the train occupies nothing, and its newest registration is a TTL old — is released whole: the
 * same rule `OrphanReservationSweeper` applies before its `releaseRouteDetailed`. The registry's
 * query sees only the blocks it attributes to a train, so a train physically standing on any other
 * block ([RouteCandidateScreen.standingTrainIds], the Issue #893 state) is dropped here too.
 *
 * **Phase 2: the stalled tail of a train on the track** (traffic-simulation-expert ruling D1–D9 on
 * #1220). [TailStallTracker] judges which trains standing on part of their holding have made no
 * progress for the TTL (the snapshot, the stall rule and its clock). A train stalled for the TTL
 * hands its tail to the same release: it keeps the occupied and approach-locked blocks and frees
 * the rest, or frees nothing when the PathInfo cannot be trimmed to the kept blocks. A train with no
 * tail (the #943 waiter at a STOP signal, which has consumed its leg) is skipped silently. This
 * expiry's own release is not progress: the tracker keeps the clock with the remaining tail
 * ([TailStallTracker.keepClock]), so a deferred head is retried on the next call. A refused release
 * ([PathRelease.refused]: the PathInfo cannot be trimmed, so nothing is freed while the train stands)
 * restarts the clock instead ([TailStallTracker.restartClock], Issue #1257): the refused tail is
 * retried once per TTL, not on every call, and stays in its episode in between.
 *
 * **Approach lock (Issue #1050).** The release keeps a block a train may be committed to, drops
 * the signals to STOP and frees the rest (contract: [ApproachLockedPathRelease.releasePathDetailed];
 * booking window: `RouteReleaser.approachLockDeferredUntil`). The holding is offered again on the
 * next call. A completion is logged and counted once, on the call that frees the
 * last un-entered block; a deferral is logged at INFO once per stall episode of the train, later
 * ones at DEBUG (ruling D5). When even the blocks the train stands on cannot end the PathInfo, the
 * release refuses before any signal reset and is retried once per TTL (Issue #1257), so those calls
 * leave the train's aspects as they are; the releaser logs that refusal at INFO once per train, not
 * once per episode (Issue #1242).
 *
 * [expireStale] with no exempt train is the loop tick ([ReservationExpiry.expireStaleReservations]
 * on the service): the simulation loops call it once per control step, and it judges every train.
 * [DefaultPathReservationService.reservePath] and [DefaultPathReservationService.reservePathToAny]
 * call it at their top with the requesting train exempt. It never runs per attempt inside
 * [PathReservationService.reservePathToAnyNextSemaphore], whose attempts call the internal
 * [DefaultPathReservationService.reservePath] overload so an expiry cannot move the before/after
 * snapshots its bypass rollback relies on, and
 * [PathReservationService.isPathToAnyNextSemaphoreAvailable] stays a pure query. A release that
 * throws is contained and logged, so it cannot fail the request that triggered it; the holding is
 * offered again on the next call.
 *
 * Extracted from [DefaultPathReservationService] in the SP12 decomposition (the service stays the
 * single facade; the owner thread on the PR body of #1226): the public class delegates the trigger
 * here and keeps no expiry state of its own. The phase-2 progress state lives in this class's
 * [TailStallTracker], never in the registry (ruling D3).
 *
 * **Thread safety: none, like [DefaultPathReservationService]** — runs on the simulation thread,
 * like every other reservation call.
 *
 * @param ttlSimSeconds The configured reservation TTL, in simulated seconds: the service
 *   constructor's `reservationTtlSimSeconds`, which defaults to
 *   [DefaultPathReservationService.DEFAULT_RESERVATION_TTL_SIM_SECONDS]. One TTL for both phases
 *   (ruling D8)
 * @param expiryRelease The release [expireStale] hands a stale holding or a stalled tail to: always
 *   [RouteReleaser.releasePathDetailed] in production. A constructor parameter rather than a writable
 *   hook, so a test that must pin that a throwing release is contained (Issue #1174) builds its own
 *   expiry over the same registry and candidate screen
 * @param expiryClocks The context's expiry clocks seam (Issue #1484, ruling C1): a frozen train (a hold is live on
 *   it) is in neither phase's candidates, and both phases count from the train's floor at the earliest (the end of
 *   its latest hold). [ExpiryClockReading.NONE] changes nothing
 * @param actObservers The context's expiry act observer slot (Issue #1622): its observer, when one is installed, sees
 *   each counted act right after its counter; an empty slot costs one read per act and nothing else
 * @param completeDeferredCancels runs first in every [expireStale] call with its `exceptTrainId`: the completion of
 *   the dispatcher cancels approach locking deferred (`DeferredCancelTable.complete`, Issue #1664). It counts
 *   nothing here
 * @since Issue #1174
 */
internal class DefaultReservationExpiry(
	private val registry: PathReservationRegistry,
	private val candidateScreen: RouteCandidateScreen,
	private val ttlSimSeconds: Double,
	private val expiryRelease: (String) -> PathRelease,
	private val expiryClocks: ExpiryClockReading = ExpiryClockReading.NONE,
	private val actObservers: ExpiryActObservers = ExpiryActObservers(),
	private val completeDeferredCancels: (String?) -> Unit = {}
) {
	companion object {
		/** Rounding factor of the logged expiry age (one decimal). */
		private const val TENTHS: Double = 10.0
	}

	private val logger = KotlinLogging.logger {}

	/**
	 * Holdings [expireStale] has released completely since this expiry was built
	 * (Issue #1174). A holding approach locking deferred is counted once, when its release completes.
	 */
	internal var expiredHoldingCount: Int = 0
		private set

	/**
	 * Stalled RESERVED tails of occupying trains [expireStale] has released completely (Issue
	 * #1220), counted once, on the call that frees the last un-entered block.
	 */
	internal var expiredTailCount: Int = 0
		private set

	/** See [ExpiryTotalsQuery.wholeHoldingExpiryActs] (Issue #1476). */
	internal var wholeHoldingExpiryActs: Int = 0
		private set

	/** See [ExpiryTotalsQuery.tailExpiryActs] (Issue #1476). */
	internal var tailExpiryActs: Int = 0
		private set

	/** See [ExpiryTotalsQuery.requestExpiryActs] (Issue #1476). */
	internal var requestExpiryActs: Int = 0
		private set

	/**
	 * Trains whose current expiry episode has already been counted as an act (Issue #1476): the first
	 * call that changed railway state counted it, so its deferred retries do not. An entry clears when
	 * the episode completes, or when the train leaves both phases' candidate sets (an LLM cancel or a
	 * new claim ended the episode), like [deferralLoggedTrains].
	 */
	private val countedEpisodeTrains = mutableSetOf<String>()

	/**
	 * Trains whose expiry release threw and was logged at WARN; later failures log at DEBUG
	 * (Issue #1174). An entry clears when the train leaves both phases' candidate sets (a new claim
	 * or progress restarted its clock, its holding stopped being a phase-1 candidate, or its release
	 * completed) or on an expiry that did not
	 * attempt its holding at all -- except the exempt requester of the current call, whose entry
	 * survives: its stale holding is still there, unchanged.
	 */
	private val failedExpiryTrains = mutableSetOf<String>()

	/**
	 * Trains whose deferred expiry was logged at INFO; later deferrals log at DEBUG (Issue #1220
	 * ruling D5, #1228). Cleared like [failedExpiryTrains].
	 */
	private val deferralLoggedTrains = mutableSetOf<String>()

	/** Phase 2's stall judgement (Issue #1220): which occupying trains have stalled for the TTL. */
	private val stallTracker = TailStallTracker(registry, ttlSimSeconds, expiryClocks = expiryClocks)

	/**
	 * Release every stale holding and every stalled tail, and return how many of them it released
	 * completely. [exceptTrainId] is `null` on the loop tick, which judges every train; at the top
	 * of a request it is the requesting train, which is exempt (Issue #1174 ruling): its new claim
	 * restarts its clock, as it restarts the #847 sweeper's. Expiring it first would empty its
	 * footprint, so `rejectNonContiguousStart` would pass vacuously (ruling D8) and a mid-station
	 * extension would be granted as an orphan route. If the request fails, the next loop tick
	 * expires the holding. The exempt train's phase-2 snapshot is neither judged nor taken.
	 */
	internal fun expireStale(exceptTrainId: String?): Int {
		// Issue #1664: the dispatcher's deferred cancels complete first, so one whose window ends on the tick the TTL
		// falls on frees its route before C1 would count it. The requester of this call is skipped.
		completeDeferredCancels(exceptTrainId)
		val stale = staleHoldings(exceptTrainId)
		val stalled = stallTracker.stalled(exceptTrainId)
		if (stale.isEmpty() &&
			stalled.isEmpty() &&
			failedExpiryTrains.isEmpty() &&
			deferralLoggedTrains.isEmpty() &&
			countedEpisodeTrains.isEmpty()
		) {
			return 0
		}
		// A train no longer in the candidate set gets a fresh WARN / INFO should it fail or defer again.
		// The exempt requester's holding is not attempted here, so its old markers must survive
		// the call: a failed self-request may not silence the next tick's WARN (Issue #1174).
		// A train backing off after a refused tail release is still in its episode (Issue #1257): its
		// markers survive the calls between its retries, as they did when it was retried on every call.
		val attempted =
			stale.map { it.trainId } + stalled.map { it.holding.trainId } + stallTracker.backingOff() +
				listOfNotNull(exceptTrainId)
		failedExpiryTrains.retainAll(attempted.toSet())
		deferralLoggedTrains.retainAll(attempted.toSet())
		countedEpisodeTrains.retainAll(attempted.toSet())
		// Each completed expiry is counted by [countAndAnnounce], before its event is delivered; each
		// act by [countAct], on the first call of its episode that changed railway state (Issue #1476).
		val onRequest = exceptTrainId != null
		return stale.count { expireHolding(it, onRequest) } + stalled.count { expireTail(it, onRequest) }
	}

	/**
	 * The answer of the service's [ExpiryDeadlineQuery.expiresAt] (Issue #1249): phase 1's deadline for an
	 * un-entered holding of a train that stands on nothing, else phase 2's from the train's stall clock; both
	 * counted from the clock floor at the earliest. A plain member, not an implemented [ExpiryDeadlineQuery]:
	 * [DefaultPathReservationService] is the one facade that answers the query.
	 */
	fun expiresAt(trainId: String): Double? {
		if (expiryClocks.isFrozen(trainId)) return null
		val start = unenteredClockStart(trainId) ?: stallTracker.clockStart(trainId) ?: return null
		val floor = expiryClocks.floor(trainId)
		return (if (floor != null) maxOf(start, floor) else start) + ttlSimSeconds
	}

	/** The newest registration of [trainId]'s holding when every block of it is un-entered and the train stands on none. */
	private fun unenteredClockStart(trainId: String): Double? {
		val blocks = registry.getBlocks(trainId)
		if (blocks.isEmpty() || !blocks.all(::isUnenteredReservation)) return null
		if (trainId in candidateScreen.standingTrainIds()) return null
		return blocks.mapNotNull(registry::getRegisteredAtSimTime).maxOrNull()
	}

	/** Phase 1's candidates: stale whole-route holdings of trains that stand on nothing. */
	private fun staleHoldings(exceptTrainId: String?): List<ExpiredHolding> {
		val reported = onRunningClocks(registry.expiredHoldings(ttl = ttlSimSeconds))
		if (reported.isEmpty()) return reported
		// One graph scan per call, not one per candidate (Issue #1229).
		val standing = candidateScreen.standingTrainIds()
		return reported
			.filter { it.trainId != exceptTrainId }
			// The registry judges occupancy only over the blocks it attributes to the train; a train
			// standing on a block it holds no entry for (Issue #893) is on the track all the same.
			.filterNot { it.trainId in standing }
	}

	/**
	 * [reported] without the holdings whose clocks stand still (a hold is live on the train) or restarted less than a
	 * TTL ago (Issue #1484, ruling C1): the age counts from the train's floor at the earliest. Unchanged when no
	 * train is frozen and none has a floor.
	 */
	private fun onRunningClocks(reported: List<ExpiredHolding>): List<ExpiredHolding> {
		if (reported.isEmpty()) return reported
		return reported.mapNotNull { holding ->
			val trainId = holding.trainId
			val floor = expiryClocks.floor(trainId)
			when {
				expiryClocks.isFrozen(trainId) -> {
					null
				}

				floor == null -> {
					holding
				}

				else -> {
					val sinceFloor = registry.simTimeNow() - floor
					if (sinceFloor < ttlSimSeconds) {
						null
					} else {
						holding.copy(ageSimSeconds = minOf(holding.ageSimSeconds, sinceFloor))
					}
				}
			}
		}
	}

	/** Release one stale [holding]; `true` when nothing of it is left. */
	private fun expireHolding(
		holding: ExpiredHolding,
		onRequest: Boolean
	): Boolean {
		val trainId = holding.trainId
		val age = roundedToTenth(holding.ageSimSeconds)
		val release = releaseContained(trainId) ?: return false
		countAct(trainId, release, onRequest, ReservationExpired.Kind.WHOLE_HOLDING)
		if (release.deferred.isNotEmpty()) {
			logDeferral(trainId) {
				"Reservation expiry deferred for '$trainId': no new claim for ${age}s of simulated time " +
					"(TTL ${ttlSimSeconds}s), but approach locking kept ${release.deferred.size} " +
					"block(s) reserved with signals at STOP; retried on the next call (Issue #1174)"
			}
			return false
		}
		deferralLoggedTrains.remove(trainId)
		countedEpisodeTrains.remove(trainId)
		countAndAnnounce(
			ReservationExpired(
				trainId,
				ReservationExpired.Kind.WHOLE_HOLDING,
				release.released,
				emptyList(),
				holding.ageSimSeconds,
				ttlSimSeconds,
				currentSimulationTime()
			)
		)
		logger.info {
			"Reservation expired for '$trainId': no new claim for ${age}s of simulated time " +
				"(TTL ${ttlSimSeconds}s); released the remaining ${release.released.size} un-entered " +
				"block(s) through releasePathDetailed (Issue #1174)"
		}
		return true
	}

	/**
	 * Release the un-entered tail of one [stalled] train (Issue #1220); `true` when none of its
	 * tail is left. The blocks it stands on stay: the release keeps them.
	 */
	private fun expireTail(
		stalled: TailStallTracker.StalledTail,
		onRequest: Boolean
	): Boolean {
		val trainId = stalled.holding.trainId
		val age = roundedToTenth(stalled.stalledForSimSeconds)
		// After a refusal the clock restarted, so the age counts only the time since that retry.
		val since = if (stalled.snapshot.afterRefusal) "another " else ""
		val release = releaseContained(trainId) ?: return false
		countAct(trainId, release, onRequest, ReservationExpired.Kind.OCCUPYING_TRAIN_TAIL)
		val remaining = registry.getBlocks(trainId).filter(::isUnenteredReservation)
		if (remaining.isNotEmpty()) {
			// This expiry's own release is not progress. A refusal frees nothing while the train stands,
			// so its clock restarts and it is retried a TTL later (Issue #1257); a deferral keeps the
			// clock, so the rest is retried on the next call.
			val cause =
				if (release.refused) {
					stallTracker.restartClock(stalled, remaining.toSet())
					"a PathInfo that cannot be trimmed to the blocks the train stands on; refused, so retried " +
						"after another TTL"
				} else {
					stallTracker.keepClock(stalled, remaining.toSet())
					"approach locking kept them (the PathInfo cannot be cut past an approach-locked block, " +
						"or a drop failed); retried on the next call"
				}
			logDeferral(trainId) {
				"Reservation tail expiry deferred for '$trainId': no progress for $since${age}s of simulated time " +
					"(TTL ${ttlSimSeconds}s), but ${remaining.size} un-entered block(s) stay reserved -- " +
					"$cause (Issue #1220)"
			}
			return false
		}
		stallTracker.forget(trainId)
		deferralLoggedTrains.remove(trainId)
		countedEpisodeTrains.remove(trainId)
		countAndAnnounce(
			ReservationExpired(
				trainId,
				ReservationExpired.Kind.OCCUPYING_TRAIN_TAIL,
				release.released,
				stalled.holding.occupied,
				stalled.stalledForSimSeconds,
				ttlSimSeconds,
				currentSimulationTime()
			)
		)
		logger.info {
			"Reservation tail expired for '$trainId': no progress for ${age}s of simulated time " +
				"(TTL ${ttlSimSeconds}s); released ${release.released.size} un-entered block(s) through " +
				"releasePathDetailed and kept the ${stalled.holding.occupied.size} block(s) it stands on " +
				"(Issue #1220)"
		}
		return true
	}

	/**
	 * [expiryRelease] for [trainId], contained: a release that throws is logged at WARN once per
	 * train, then at DEBUG (Issue #1174), and yields `null`.
	 */
	private fun releaseContained(trainId: String): PathRelease? {
		val release =
			try {
				expiryRelease(trainId)
			} catch (e: Exception) {
				if (failedExpiryTrains.add(trainId)) {
					logger.warn(e) {
						"Reservation expiry of '$trainId' failed; the holding is offered again (Issue #1174)"
					}
				} else {
					logger.debug { "Reservation expiry of '$trainId' failed again: ${e.message} (Issue #1174)" }
				}
				return null
			}
		failedExpiryTrains.remove(trainId)
		return release
	}

	/**
	 * Count one expiry act of [trainId] (Issue #1476): once per episode, on the first call whose
	 * [release] changed railway state ([PathRelease.changedState]) -- it freed a block or set at least one
	 * signal to STOP. A refused release (Issue #1242) and a retry whose signals already read STOP changed
	 * nothing and are no act. An act at the top of another train's request ([onRequest]) counts under row
	 * C3, whatever its [kind]; on the loop tick under C1 or C2 by [kind].
	 */
	private fun countAct(
		trainId: String,
		release: PathRelease,
		onRequest: Boolean,
		kind: ReservationExpired.Kind
	) {
		if (!release.changedState) return
		if (!countedEpisodeTrains.add(trainId)) return
		when {
			onRequest -> requestExpiryActs++
			kind == ReservationExpired.Kind.WHOLE_HOLDING -> wholeHoldingExpiryActs++
			else -> tailExpiryActs++
		}
		// Issue #1622: the observer last, after the counter; with none installed nothing is evaluated.
		actObservers.observerForRun()?.let { observer ->
			val row =
				when {
					onRequest -> ExpiryActRow.ON_REQUEST
					kind == ReservationExpired.Kind.WHOLE_HOLDING -> ExpiryActRow.WHOLE_HOLDING
					else -> ExpiryActRow.OCCUPYING_TAIL
				}
			if (notifyExpiryAct(observer, trainId, row, currentSimulationTime(), actObserverWarned)) {
				actObserverWarned = true
			}
		}
	}

	/** Whether a failing act observer was logged at WARN already (Issue #1622): later failures log at DEBUG. */
	private var actObserverWarned = false

	/** Log a deferral of [trainId] at INFO the first time, at DEBUG afterwards (Issue #1220 ruling D5, #1228). */
	private fun logDeferral(
		trainId: String,
		message: () -> String
	) {
		if (deferralLoggedTrains.add(trainId)) logger.info(message) else logger.debug(message)
	}

	/**
	 * Count the completed expiry [event] reports, then send it on the kDisco bus, so a listener reading
	 * [expiredHoldingCount] or [expiredTailCount] sees it included (Issue #1243). The send goes through
	 * the guarded emit of the journey events, [emitCustomGuarded] (Issue #1310): a raw kDisco subscriber
	 * that throws is logged at WARN and cannot undo the completed expiry or end the process running it
	 * (in a context run the delivery guard contains it first, so the subscribers after it still get
	 * the event, Issue #1361; on a bare kDisco bus they miss it), while kDisco's process control -- a
	 * `CancellationException` or a subscriber terminating that process -- passes through, and an
	 * [Error] is never caught. An `onReservationExpired` subscriber is isolated by that function.
	 */
	private fun countAndAnnounce(event: ReservationExpired) {
		when (event.kind) {
			ReservationExpired.Kind.WHOLE_HOLDING -> expiredHoldingCount++
			ReservationExpired.Kind.OCCUPYING_TRAIN_TAIL -> expiredTailCount++
		}
		emitCustomGuarded(event)
	}

	/** [value] rounded to one decimal, so the expiry log lines stay stable to grep. */
	private fun roundedToTenth(value: Double): Double = round(value * TENTHS) / TENTHS
}
