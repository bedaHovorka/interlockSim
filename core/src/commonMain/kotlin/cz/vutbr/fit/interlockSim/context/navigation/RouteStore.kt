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

import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock

private val logger = registryLogger

/**
 * The route records of [PathReservationRegistry] (Issue #1469, ruling R1): the fourth unit of the
 * registry, beside the block, switch and PathInfo units.
 *
 * Routes follow blocks, never PathInfo. A record is opened once per successful commit
 * ([open]), and blocks leave it only through the registry's block removers ([onBlockReleased],
 * [onTrainRemoved], [clear]). Since every commit adds only blocks its train did not hold, the route
 * sets of a train partition its holding.
 *
 * Not thread-safe, like the registry.
 */
internal class RouteStore {
	private class Record(
		val id: Long,
		val trainId: String,
		val from: DynamicPathSeparator,
		val to: DynamicPathSeparator,
		val blocks: LinkedHashSet<DynamicTrackBlock>,
		val openedSize: Int,
		var enteredLatch: Boolean,
		val setAtSimTime: Double
	) {
		var renewals: Int = 0
	}

	private val routes = LinkedHashMap<Long, Record>()
	private val routeOfBlock = HashMap<DynamicTrackBlock, Long>()

	/**
	 * The id the next [open] issues. Never reset; only [withdraw] hands an id back. A withdrawn route's
	 * id is re-issued to the next commit, so among the routes that stay live ids rise in grant order and
	 * are unique for the registry's life; a withdrawn id is never observable through a snapshot or a
	 * control-step read.
	 */
	private var nextSeq: Long = 1

	/** Whether [block] belongs to a live route. */
	fun contains(block: DynamicTrackBlock): Boolean = block in routeOfBlock

	/**
	 * Open a route of [trainId] over [blocks], set at the simulated second [setAtSimTime], and return its id. The
	 * caller has checked that no block is in a route already.
	 */
	fun open(
		trainId: String,
		from: DynamicPathSeparator,
		to: DynamicPathSeparator,
		blocks: List<DynamicTrackBlock>,
		setAtSimTime: Double
	): Long {
		val id = nextSeq++
		routes[id] =
			Record(id, trainId, from, to, LinkedHashSet(blocks), blocks.size, enteredLatch = false, setAtSimTime = setAtSimTime)
		blocks.forEach { routeOfBlock[it] = id }
		logger.debug {
			"route R$id opened for '$trainId' (${blocks.size} blocks, ${separatorLabel(from)} -> ${separatorLabel(to)})"
		}
		return id
	}

	/**
	 * Delete the newest route [id] and give its id back (ruling R1 (f)): only for the bypass rollback, in
	 * the same synchronous call as the commit. Snapshot and control-step reads can never see the route
	 * then (captures run at control steps, never inside a commit); only a block-occupancy listener running
	 * inside the same commit's event emissions can see the transient route, and its id is then re-issued.
	 *
	 * Withdraw-before-free keeps the rolled-back try id-less and the preconditions checkable (id newest,
	 * blocks unshrunk); a throwing check here would leave the blocks registered behind STOPped signals
	 * (a code-bug failure mode, not an expected one).
	 *
	 * @throws IllegalStateException if [id] is not the newest issued id, is no longer live, or has lost
	 *   a block since it was opened
	 */
	fun withdraw(id: Long) {
		check(id == nextSeq - 1) { "Route R$id cannot be withdrawn: the newest route id is R${nextSeq - 1}" }
		val record = checkNotNull(routes[id]) { "Route R$id cannot be withdrawn: it is no longer held" }
		check(record.blocks.size == record.openedSize) {
			"Route R$id cannot be withdrawn: it lost blocks since it was opened"
		}
		routes.remove(id)
		record.blocks.forEach { routeOfBlock.remove(it) }
		nextSeq--
		logger.debug { "route R$id withdrawn for '${record.trainId}'" }
	}

	/**
	 * Count one renewal of the live route [id] (Issue #1589) and return it as a copy, or `null` when no live route
	 * has that id. Nothing else of the record changes: not its blocks and not its set second; the returned copy
	 * carries the entered latch as the read sees it now (`toHeldRoute` re-derives it, like `get` and `snapshot`).
	 */
	fun renew(id: Long): HeldRoute? {
		val record = routes[id] ?: return null
		record.renewals++
		logger.debug { "route R$id of '${record.trainId}' renewed (${record.renewals} renewals)" }
		return record.toHeldRoute()
	}

	/** Drop [block] from its route; a route left without blocks is deleted for good. */
	fun onBlockReleased(block: DynamicTrackBlock) {
		val id = routeOfBlock.remove(block) ?: return
		val record = routes.getValue(id)
		// Refresh the latch before the block leaves: it is one of the three points the latch is computed at.
		latchEntered(record)
		record.blocks.remove(block)
		if (record.blocks.isEmpty()) {
			routes.remove(id)
			logger.debug { "route R$id of '${record.trainId}' released its last block" }
		}
	}

	/** Delete every route of [trainId]. */
	fun onTrainRemoved(trainId: String) {
		val gone = routes.values.filter { it.trainId == trainId }
		gone.forEach { record ->
			routes.remove(record.id)
			record.blocks.forEach { routeOfBlock.remove(it) }
		}
	}

	/** Delete every route. The id counter is kept, so ids stay monotonic for the registry's life. */
	fun clear() {
		routes.clear()
		routeOfBlock.clear()
	}

	/** Every live route in id order, as copies, with the entered latch refreshed. */
	fun snapshot(): List<HeldRoute> = routes.values.map { it.toHeldRoute() }

	/** The live route [id] as a copy, or `null`. */
	fun get(id: Long): HeldRoute? = routes[id]?.toHeldRoute()

	private fun Record.toHeldRoute(): HeldRoute =
		HeldRoute(id, trainId, from, to, blocks.toList(), latchEntered(this), setAtSimTime, renewals)

	/** `latched || a train stands on a block of the route now`, stored back (ruling R1 (b)). */
	private fun latchEntered(record: Record): Boolean {
		if (!record.enteredLatch && record.blocks.any(::isTrainOnBlock)) record.enteredLatch = true
		return record.enteredLatch
	}
}
