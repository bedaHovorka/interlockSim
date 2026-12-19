/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

/**
 * The depth of a command queue as one immutable value (Issue #1624): the waiting commands and the observed tick O of
 * the oldest waiting batch, published together through one atomic reference, so a reader never sees a count from
 * one moment with an O from another. Build it with [of]: a depth with no waiting command is [EMPTY], whose O is
 * [NONE]; a depth with waiting commands always names an O.
 *
 * @property count the waiting commands (not batches)
 * @property oldestObservedTick O of the oldest waiting batch, [NONE] when [count] is 0
 * @since Issue #1624 (Goal 9B SP10.8)
 */
class QueueDepth private constructor(
	val count: Int,
	val oldestObservedTick: Long
) {
	override fun equals(other: Any?): Boolean =
		other is QueueDepth && other.count == count && other.oldestObservedTick == oldestObservedTick

	override fun hashCode(): Int = 31 * count + oldestObservedTick.hashCode()

	override fun toString(): String = "QueueDepth(count=$count, oldestObservedTick=$oldestObservedTick)"

	companion object {
		/** [oldestObservedTick] of a depth with no waiting command. */
		const val NONE: Long = -1L

		/** The depth of a queue with no waiting command. */
		val EMPTY: QueueDepth = QueueDepth(0, NONE)

		/**
		 * The depth of [count] waiting commands whose oldest batch was observed at [oldestObservedTick]; [EMPTY] when
		 * [count] is 0, whatever [oldestObservedTick] says.
		 */
		fun of(
			count: Int,
			oldestObservedTick: Long
		): QueueDepth {
			require(count >= 0) { "A queue depth cannot be negative: $count" }
			if (count == 0) return EMPTY
			require(oldestObservedTick != NONE) { "$count waiting commands name no oldest observed tick" }
			return QueueDepth(count, oldestObservedTick)
		}
	}
}

/**
 * What one drain of a [LowLevelCommandQueue] took (Issue #1624, review thread 2): its [number] (1 for a queue's first
 * drain, counting empty drains; 0 before any drain) and the [depth] of the batches it took, published as one value
 * inside the drain's critical section. A drain takes every queued batch, so [depth] is also exactly what waited in
 * the queue at that drain: the commands taken and O of the oldest batch taken ([QueueDepth.EMPTY] for an empty drain).
 *
 * @since Issue #1624 (Goal 9B SP10.8)
 */
data class DrainedDepth(
	val number: Long,
	val depth: QueueDepth
) {
	companion object {
		/** The value of a queue that was never drained. */
		val NEVER: DrainedDepth = DrainedDepth(0L, QueueDepth.EMPTY)
	}
}
