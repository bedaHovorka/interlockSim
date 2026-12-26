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
import cz.vutbr.fit.interlockSim.context.rethrowProcessControl
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * A deferred dispatcher cancel the kernel completed by itself (Issue #1664): the time release (*časové rušení
 * závěru*) of a cancel that approach locking (*přibližovací závěr*) had deferred.
 *
 * @property trainId the train whose route was cancelled
 * @property routeId the route id of a cancel by id (`ReleaseRoute`, `EmergencyCancel`); `null` for a by-train cancel
 * @property author the author of the cancel, which the completion keeps (ADR row C7); `null` for an unattributed one
 * @property deferredAt the simulated second the cancel was first deferred and registered
 * @property completedAt the simulated second the kernel completed it
 * @property released the blocks the completion freed
 * @since Issue #1664
 */
data class CompletedDeferredCancel(
	val trainId: String,
	val routeId: Long?,
	val author: ActionAuthor?,
	val deferredAt: Double,
	val completedAt: Double,
	val released: List<DynamicTrackBlock>
)

/**
 * The pending deferred cancels of [DefaultPathReservationService] (Issue #1664; ruling of the
 * traffic-simulation-expert and the railway-civil-engineer, 2026-12-14: fork 1 (a), fork 2 (A)).
 *
 * The command executor registers a dispatcher cancel the kernel deferred ([rememberTrainCancel],
 * [rememberRouteCancel]); [complete] runs at the start of every expiry call, before C1, and finishes each pending
 * cancel by running the same detailed release again. The release itself decides whether the booking window has
 * ended and no train is in approach any more, so neither rule is restated here. A release that still defers or is
 * refused keeps the entry; C1 at the TTL stays the backstop.
 *
 * An entry is dropped without a release when the train holds none of its blocks any more (a re-issued cancel or
 * another release freed them), when the train is unregistered ([forget]), and -- voided, with an INFO line -- when
 * the train was granted a route after the deferral (a later act of the dispatcher replaces the pending cancel) or
 * has entered a deferred block.
 *
 * Grants are recorded when they happen ([onGrant], called by the service at every successful commit that opens a
 * route; [onWithdraw] takes back the route a bypass rollback withdraws), so a grant voids the entry even when the
 * granted route is freed again before the next expiry call.
 *
 * Reroute exemption (ruling of the traffic-simulation-expert, 2026-12-15): a reroute is one act (*rušení jízdní
 * cesty* + setting the new route), so its replacement does not void the cancel it completes. A later route is exempt
 * only if ALL hold: the entry is a cancel by route id; the route was granted as the replacement of exactly that id
 * ([onGrant] with `replacesRouteId`); it shares no block with the entry's blocks; it is not in the cancelled route's
 * chain at completion ([chainIdsOf]). Any other later route still voids the entry; a replacement freed again before
 * the completion no longer counts.
 *
 * One entry per train. A re-issued cancel of a pending one keeps the first entry, its deferral time and its author --
 * unless a grant superseded that entry: then the re-issue is the dispatcher's newest act and replaces it.
 *
 * **NOT thread-safe**, like the service it belongs to: simulation thread only.
 *
 * @property registry the service's ownership registry and route records
 * @property releaseTrain [RouteReleaser.releasePathDetailed]
 * @property releaseChain [RouteReleaser.releaseRouteChain]
 * @property chainIdsOf [RouteReleaser.chainIdsOf]: the ids of a live route's chain, as its chain release takes it
 * @property inBookingWindow [RouteReleaser.inBookingWindow]: whether a block's booking window is still open, so a
 *   release now would only defer again; checked first, so an open window costs no release and no INFO line
 * @since Issue #1664
 */
internal class DeferredCancelTable(
	private val registry: PathReservationRegistry,
	private val releaseTrain: (String) -> PathRelease,
	private val releaseChain: (Long) -> RouteChainRelease,
	private val chainIdsOf: (Long) -> List<Long>,
	private val inBookingWindow: (DynamicTrackBlock) -> Boolean
) {
	private class Pending(
		val trainId: String,
		val routeId: Long?,
		val author: ActionAuthor?,
		val blocks: Set<DynamicTrackBlock>,
		val deferredAt: Double
	) {
		/** The routes granted as the replacement of [routeId] ([onGrant] with `replacesRouteId == routeId`). */
		val replacements = mutableSetOf<Long>()

		/** Every other route granted to the train after the deferral ([onGrant]): each one voids the entry. */
		val grants = mutableSetOf<Long>()

		val label: String get() = routeId?.let { "route R$it of '$trainId'" } ?: "the routes of '$trainId'"
	}

	private val pending = LinkedHashMap<String, Pending>()
	private val completed = mutableListOf<CompletedDeferredCancel>()

	/** See [ApproachLockedPathRelease.completedDeferredCancels]. */
	fun completed(): List<CompletedDeferredCancel> = completed.toList()

	/** Whether a cancel of [trainId] is pending. */
	fun isPending(trainId: String): Boolean = trainId in pending

	/**
	 * See [ApproachLockedPathRelease.rememberDeferredTrainCancel]. The entry waits only for the blocks the train has
	 * not entered: the occupied head (and the protection the release keeps for it) is never what the cancel defers,
	 * and leaves with the train. A train that keeps nothing but its occupied head registers nothing.
	 */
	fun rememberTrainCancel(
		trainId: String,
		author: ActionAuthor?
	): Boolean = remember(trainId, null, registry.getBlocks(trainId).filterNot(::isTrainOnBlock), author)

	/** See [ApproachLockedPathRelease.rememberDeferredRouteCancel]. */
	fun rememberRouteCancel(
		routeId: Long,
		author: ActionAuthor?
	): Boolean {
		val route = registry.heldRoute(routeId) ?: return false
		val chainBlocks = chainIdsOf(routeId).flatMap { registry.heldRoute(it)?.blocks.orEmpty() }
		return remember(route.trainId, routeId, chainBlocks, author)
	}

	/**
	 * Records that route [routeId] was granted to [trainId], at the commit that opened it. With a pending entry of the
	 * train it is either the noted replacement ([replacesRouteId] is exactly the entry's cancelled route id, a reroute)
	 * or a later act of the dispatcher that supersedes the entry. Without a pending entry, a no-op.
	 */
	fun onGrant(
		trainId: String,
		routeId: Long,
		replacesRouteId: Long?
	) {
		val entry = pending[trainId] ?: return
		if (entry.routeId != null && replacesRouteId == entry.routeId) {
			entry.replacements += routeId
			logger.debug { "deferred cancel of ${entry.label}: R$routeId noted as its replacement" }
		} else {
			entry.grants += routeId
			logger.debug { "deferred cancel of ${entry.label}: R$routeId granted after the deferral supersedes it" }
		}
	}

	/** Takes back [onGrant] for route [routeId] of [trainId], which a bypass rollback withdrew (no grant happened). */
	fun onWithdraw(
		trainId: String,
		routeId: Long
	) {
		val entry = pending[trainId] ?: return
		entry.grants -= routeId
		entry.replacements -= routeId
	}

	/** The replacements noted for the pending cancel of [trainId]; empty when none is pending. */
	fun replacementsOf(trainId: String): Set<Long> = pending[trainId]?.replacements?.toSet().orEmpty()

	/** Drops the entry of [trainId] (the train left the registry). */
	fun forget(trainId: String) {
		pending.remove(trainId)
	}

	/**
	 * Completes every pending cancel whose release now goes ahead; [exceptTrainId], the requester of the reservation
	 * call this expiry runs in, is skipped.
	 */
	fun complete(exceptTrainId: String?) {
		if (pending.isEmpty()) return
		pending.values.filter { it.trainId != exceptTrainId }.forEach(::attempt)
	}

	private fun remember(
		trainId: String,
		routeId: Long?,
		blocks: List<DynamicTrackBlock>,
		author: ActionAuthor?
	): Boolean {
		if (blocks.isEmpty()) return false
		val existing = pending[trainId]
		if (existing != null && registry.getBlocks(trainId).any { it in existing.blocks }) {
			val superseding = supersedingRoutes(existing)
			if (superseding.isEmpty()) {
				logger.debug { "deferred cancel of ${existing.label}: already pending since t=${existing.deferredAt}" }
				return false
			}
			logger.debug { "deferred cancel of ${existing.label}: superseded by ${superseding.map { "R$it" }}, replaced" }
		}
		val entry = Pending(trainId, routeId, author, blocks.toSet(), currentSimulationTime())
		pending[trainId] = entry
		logger.info {
			"deferred cancel of ${entry.label} by $author: approach locking keeps ${blocks.size} block(s); the kernel " +
				"completes it once the booking window has ended and no train is in approach (Issue #1664)"
		}
		return true
	}

	private fun attempt(entry: Pending) {
		val trainId = entry.trainId
		val held = registry.getBlocks(trainId)
		val kept = entry.blocks.filter { it in held }
		if (kept.isEmpty()) {
			drop(entry)
			logger.debug { "deferred cancel of ${entry.label}: its blocks were freed by another release" }
			return
		}
		val later = supersedingRoutes(entry)
		if (later.isNotEmpty()) {
			void(entry, "route(s) ${later.map { "R$it" }} were granted to the train after the deferral")
			return
		}
		val routes = registry.heldRoutes().filter { it.trainId == trainId }
		val replacement = routes.firstOrNull { it.id in entry.replacements }
		// A by-train entry holds only unentered blocks, so for it the train's own entered route says nothing.
		val routeEntered = entry.routeId != null && routes.any { it.entered && it.blocks.any(kept::contains) }
		if (kept.any(::isTrainOnBlock) || routeEntered) {
			void(entry, "the train has entered a deferred block")
			return
		}
		// Same windows the release reads: a release now would only defer again (and log it again).
		if (kept.any(inBookingWindow)) return
		val release =
			try {
				releaseOf(entry) ?: return
			} catch (e: Exception) {
				rethrowProcessControl(e)
				logger.warn(e) { "deferred cancel of ${entry.label}: the completing release failed; retried next call" }
				return
			}
		// Done once none of the entry's blocks is kept any more; the occupied head a by-train release keeps is not one.
		if (release.refused || release.deferred.any { it in entry.blocks }) return
		drop(entry)
		val now = currentSimulationTime()
		completed += CompletedDeferredCancel(trainId, entry.routeId, entry.author, entry.deferredAt, now, release.released)
		val keptReplacement = replacement?.let { "; replacement R${it.id} kept" }.orEmpty()
		logger.info {
			"deferred cancel of ${entry.label} by ${entry.author} completed at t=$now (deferred at t=${entry.deferredAt}): " +
				"freed ${release.released.size} block(s) after the booking window$keptReplacement (Issue #1664)"
		}
	}

	/**
	 * The routes granted after the deferral that void [entry]: every recorded grant, and each noted replacement that
	 * is still live but not exempt -- it shares a block with the entry's blocks or lies in the cancelled route's chain.
	 * A replacement freed again no longer counts.
	 */
	private fun supersedingRoutes(entry: Pending): List<Long> {
		val routeId = entry.routeId
		val failedReplacements =
			entry.replacements.filter { id ->
				val route = registry.heldRoute(id) ?: return@filter false
				routeId == null || route.blocks.any { it in entry.blocks } || id in chainIdsOf(routeId)
			}
		return (entry.grants + failedReplacements).sorted()
	}

	/** The detailed release of [entry]; `null` (entry dropped) when its route is no longer live or is entered. */
	private fun releaseOf(entry: Pending): PathRelease? {
		val routeId = entry.routeId ?: return releaseTrain(entry.trainId)
		val chain = releaseChain(routeId)
		if (chain.state != RouteChainState.LIVE) {
			void(entry, "route R$routeId is ${chain.state.name.lowercase().replace('_', ' ')}")
			return null
		}
		return chain.release
	}

	/** Removes [entry] only while it is still the train's entry (a re-entrant call may have replaced it). */
	private fun drop(entry: Pending) {
		if (pending[entry.trainId] === entry) pending.remove(entry.trainId)
	}

	private fun void(
		entry: Pending,
		reason: String
	) {
		drop(entry)
		logger.info {
			"deferred cancel of ${entry.label} by ${entry.author} voided: $reason; nothing freed, a re-issued cancel " +
				"or the expiry frees it (Issue #1664)"
		}
	}
}
