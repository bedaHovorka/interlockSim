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
 * Reroute exemption (ruling of the traffic-simulation-expert, 2026-12-15): a reroute is one act (*rušení jízdní
 * cesty* + setting the new route), so its replacement does not void the cancel it completes. A later route is exempt
 * only if ALL hold: the entry is a cancel by route id; the route was granted as the replacement of exactly that id
 * ([noteReplacement]); it shares no block with the entry's blocks; it is not in the cancelled route's chain at
 * completion ([chainIdsOf]). Any other later route still voids the entry. One entry per train; a re-issued cancel of a pending one keeps the first entry, its
 * deferral time and its author.
 *
 * **NOT thread-safe**, like the service it belongs to: simulation thread only.
 *
 * @property registry the service's ownership registry and route records
 * @property releaseTrain [RouteReleaser.releasePathDetailed]
 * @property releaseChain [RouteReleaser.releaseRouteChain]
 * @property chainIdsOf [RouteReleaser.chainIdsOf]: the ids of a live route's chain, as its chain release takes it
 * @since Issue #1664
 */
internal class DeferredCancelTable(
	private val registry: PathReservationRegistry,
	private val releaseTrain: (String) -> PathRelease,
	private val releaseChain: (Long) -> RouteChainRelease,
	private val chainIdsOf: (Long) -> List<Long>
) {
	private class Pending(
		val trainId: String,
		val routeId: Long?,
		val author: ActionAuthor?,
		val blocks: Set<DynamicTrackBlock>,
		val newestRouteId: Long,
		val deferredAt: Double
	) {
		/** The routes granted as the replacement of [routeId] ([noteReplacement]). */
		val replacements = mutableSetOf<Long>()

		val label: String get() = routeId?.let { "route R$it of '$trainId'" } ?: "the routes of '$trainId'"
	}

	private val pending = LinkedHashMap<String, Pending>()
	private val completed = mutableListOf<CompletedDeferredCancel>()

	/** See [ApproachLockedPathRelease.completedDeferredCancels]. */
	fun completed(): List<CompletedDeferredCancel> = completed.toList()

	/** Whether a cancel of [trainId] is pending. */
	fun isPending(trainId: String): Boolean = trainId in pending

	/** See [ApproachLockedPathRelease.rememberDeferredTrainCancel]. */
	fun rememberTrainCancel(
		trainId: String,
		author: ActionAuthor?
	): Boolean = remember(trainId, null, registry.getBlocks(trainId), author)

	/** See [ApproachLockedPathRelease.rememberDeferredRouteCancel]. */
	fun rememberRouteCancel(
		routeId: Long,
		author: ActionAuthor?
	): Boolean {
		val route = registry.heldRoute(routeId) ?: return false
		val chainBlocks =
			registry
				.heldRoutes()
				.filter { it.trainId == route.trainId && it.id >= routeId }
				.flatMap { it.blocks }
		return remember(route.trainId, routeId, chainBlocks, author)
	}

	/**
	 * Records that route [newRouteId] of [trainId] was granted as the replacement of route [replacedRouteId] (a
	 * reroute). Only a pending cancel by id of exactly [replacedRouteId] for [trainId] takes it; otherwise a no-op.
	 */
	fun noteReplacement(
		trainId: String,
		replacedRouteId: Long,
		newRouteId: Long
	) {
		val entry = pending[trainId] ?: return
		if (entry.routeId != replacedRouteId) return
		entry.replacements += newRouteId
		logger.debug { "deferred cancel of ${entry.label}: R$newRouteId noted as its replacement" }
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
			logger.debug { "deferred cancel of ${existing.label}: already pending since t=${existing.deferredAt}" }
			return false
		}
		val newest = registry.heldRoutes().filter { it.trainId == trainId }.maxOfOrNull { it.id } ?: 0L
		val entry = Pending(trainId, routeId, author, blocks.toSet(), newest, currentSimulationTime())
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
			pending.remove(trainId)
			logger.debug { "deferred cancel of ${entry.label}: its blocks were freed by another release" }
			return
		}
		val routes = registry.heldRoutes().filter { it.trainId == trainId }
		val replacement = routes.firstOrNull { isExemptReplacement(entry, it) }
		val later = routes.filter { it.id > entry.newestRouteId && it !== replacement }
		if (later.isNotEmpty()) {
			void(entry, "route(s) ${later.map { "R${it.id}" }} were granted to the train after the deferral")
			return
		}
		if (kept.any(::isTrainOnBlock) || routes.any { route -> route.entered && route.blocks.any { it in kept } }) {
			void(entry, "the train has entered a deferred block")
			return
		}
		val release =
			try {
				releaseOf(entry) ?: return
			} catch (e: Exception) {
				rethrowProcessControl(e)
				logger.warn(e) { "deferred cancel of ${entry.label}: the completing release failed; retried next call" }
				return
			}
		if (release.refused || release.deferred.isNotEmpty()) return
		pending.remove(trainId)
		val now = currentSimulationTime()
		completed += CompletedDeferredCancel(trainId, entry.routeId, entry.author, entry.deferredAt, now, release.released)
		val keptReplacement = replacement?.let { "; replacement R${it.id} kept" }.orEmpty()
		logger.info {
			"deferred cancel of ${entry.label} by ${entry.author} completed at t=$now (deferred at t=${entry.deferredAt}): " +
				"freed ${release.released.size} block(s) after the booking window$keptReplacement (Issue #1664)"
		}
	}

	/**
	 * Whether [route], granted after the deferral, is the exempt replacement of [entry]: a cancel by id, noted as the
	 * replacement of exactly that id, disjoint from the entry's blocks and outside the cancelled route's chain.
	 */
	private fun isExemptReplacement(
		entry: Pending,
		route: HeldRoute
	): Boolean {
		val routeId = entry.routeId ?: return false
		return route.id > entry.newestRouteId &&
			route.id in entry.replacements &&
			route.blocks.none { it in entry.blocks } &&
			route.id !in chainIdsOf(routeId)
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

	private fun void(
		entry: Pending,
		reason: String
	) {
		pending.remove(entry.trainId)
		logger.info {
			"deferred cancel of ${entry.label} by ${entry.author} voided: $reason; nothing freed, a re-issued cancel " +
				"or the expiry frees it (Issue #1664)"
		}
	}
}
