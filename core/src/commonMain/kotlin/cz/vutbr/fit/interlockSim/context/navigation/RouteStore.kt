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
 * One live route record as the kernel reads it (Issue #1469, ruling R2.4): the blocks one successful
 * commit added, which of them the owner still holds, and whether the owner has entered the route.
 *
 * A copy: changing the registry later does not change a [HeldRoute] already read. Live types are
 * allowed here because this is the kernel; only `ports` turns them into names (`RouteReading`).
 *
 * @property id The route id, unique for the registry's life and issued in grant order from 1.
 * @property trainId The owning train.
 * @property from The start of the PathInfo segment the commit registered; it equals the previous
 *   route's [to] when the train already held a route.
 * @property to The commit's target.
 * @property blocks The blocks of the route the owner still holds, in the commit's path order. Never
 *   empty: a route whose last block goes is deleted.
 * @property entered `true` once the owner has stood on a block of the route at any registry touch of
 *   it (a latch that never resets, ruling R1 (b)).
 */
data class HeldRoute(
	val id: Long,
	val trainId: String,
	val from: DynamicPathSeparator,
	val to: DynamicPathSeparator,
	val blocks: List<DynamicTrackBlock>,
	val entered: Boolean
)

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
		var enteredLatch: Boolean
	)

	private val routes = LinkedHashMap<Long, Record>()
	private val routeOfBlock = HashMap<DynamicTrackBlock, Long>()

	/** The id the next [open] issues. Never reset, so an id is never reused in the registry's life. */
	private var nextSeq: Long = 1

	/** Whether [block] belongs to a live route. */
	fun contains(block: DynamicTrackBlock): Boolean = block in routeOfBlock

	/**
	 * Open a route of [trainId] over [blocks] and return its id. The caller has checked that no block
	 * is in a route already.
	 */
	fun open(
		trainId: String,
		from: DynamicPathSeparator,
		to: DynamicPathSeparator,
		blocks: List<DynamicTrackBlock>
	): Long {
		val id = nextSeq++
		routes[id] = Record(id, trainId, from, to, LinkedHashSet(blocks), blocks.size, enteredLatch = false)
		blocks.forEach { routeOfBlock[it] = id }
		logger.debug {
			"route R$id opened for '$trainId' (${blocks.size} blocks, ${separatorLabel(from)} -> ${separatorLabel(to)})"
		}
		return id
	}

	/**
	 * Delete the newest route [id] and give its id back (ruling R1 (f)): only for a rollback in the same
	 * synchronous call as the commit, before anything can have read the id.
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

	/** Delete every route. The id counter is kept, so ids stay unique for the registry's life. */
	fun clear() {
		routes.clear()
		routeOfBlock.clear()
	}

	/** Every live route in id order, as copies, with the entered latch refreshed. */
	fun snapshot(): List<HeldRoute> = routes.values.map { it.toHeldRoute() }

	/** The live route [id] as a copy, or `null`. */
	fun get(id: Long): HeldRoute? = routes[id]?.toHeldRoute()

	private fun Record.toHeldRoute(): HeldRoute =
		HeldRoute(id, trainId, from, to, blocks.toList(), entered = latchEntered(this))

	/** `latched || owner stands on a block of the route now`, stored back (ruling R1 (b)). */
	private fun latchEntered(record: Record): Boolean {
		if (!record.enteredLatch && record.blocks.any(::isTrainOnBlock)) record.enteredLatch = true
		return record.enteredLatch
	}
}
