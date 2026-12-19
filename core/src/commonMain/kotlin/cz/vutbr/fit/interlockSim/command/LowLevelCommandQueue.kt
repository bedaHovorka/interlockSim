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

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The translator output of one cycle: the low-level commands translated from one high-level batch against
 * one snapshot (command-model ADR part 1 §2, requirement 3).
 *
 * @property cycleId the dispatcher cycle the batch comes from
 * @property observedTick O, the tick of the snapshot the cycle observed
 * @property snapshotTick N, the tick of the snapshot the translator read; never before O
 * @property commands the commands, in the order to carry them out
 * @since Issue #1478 (Goal 9B SP5.5)
 */
data class LowLevelBatch(
	val cycleId: Long,
	val observedTick: Long,
	val snapshotTick: Long,
	val commands: List<LowLevelCommand>
) {
	init {
		require(snapshotTick >= observedTick) {
			"The translator's snapshot N=$snapshotTick is before the observed snapshot O=$observedTick"
		}
	}
}

/**
 * The low-level queue (command-model ADR part 1 §1, §2): a multi-producer, single-consumer queue of
 * [LowLevelBatch]es. Producers are the routing thread, the inline translator and the SEMI_AUTO approval;
 * the consumer is the simulation thread, which drains it at the control step.
 *
 * - **Batch-atomic.** [post] enqueues a whole batch in one call, and [drain] returns whole batches only,
 *   so a drain never splits a batch.
 * - **FIFO.** Batches are drained in posting order, so each producer's order is kept.
 * - **Non-blocking for the simulation thread.** The drain never waits for a command; the lock is held
 *   only for the enqueue or the swap, never across a translation or a commit.
 *
 * Common code only: the lock is `kotlinx.atomicfu.locks.SynchronizedObject`, measured to pass the
 * commonMain purity gate on JVM and linuxX64 (ADR part 1 §1, atomicfu purity result), so the queue is
 * not expect/actual. The emergency queue of #1484 uses the same idiom.
 *
 * Every arm drains its own queue of this type: the routed pipeline's (#1480) or the inline pipeline's (#1483).
 * Issue #1620 removed the old cross-thread `ActuatorCommandQueue`, so this queue is the one commit point of a
 * run (ADR part 1 §1).
 *
 * - **Published depth** (Issue #1624, ruling D5): [published] is one immutable [QueueDepth] (the waiting commands
 *   and O of the oldest waiting batch together), written through one atomic reference inside the lock after each
 *   post and drain and read without it: a single atomic load that never waits on a producer and never pairs a count
 *   of one moment with an O of another. [lastDrain] is published the same way by each drain: what that drain took.
 *   The dispatcher gauge reads them at the control step; nothing in a simulation, planner or drain decision reads
 *   them.
 *
 * @since Issue #1478 (Goal 9B SP5.5)
 */
class LowLevelCommandQueue {
	private val lock = SynchronizedObject()
	private val pending = ArrayDeque<LowLevelBatch>()
	private var commandCount = 0
	private val publishedDepth = atomic(QueueDepth.EMPTY)
	private val publishedDrain = atomic(DrainedDepth.NEVER)

	/**
	 * The queued commands (not batches) and O of the oldest queued batch, as the last post or drain published them
	 * under the lock; one atomic load, read without the lock (Issue #1624).
	 */
	val published: QueueDepth get() = publishedDepth.value

	/**
	 * What the last [drain] took, numbered, published as one value inside the drain's critical section (Issue #1624,
	 * review thread 2): the commands and O of the oldest batch at the drain's atomic boundary, so a reader on the
	 * draining thread sees exactly what that drain took, whatever a producer posted before or after it. One atomic
	 * load, read without the lock.
	 */
	val lastDrain: DrainedDepth get() = publishedDrain.value

	/** Enqueues [batch] whole, behind every batch posted before it. A copy of its command list is kept. */
	fun post(batch: LowLevelBatch) {
		val owned = batch.copy(commands = batch.commands.toList())
		synchronized(lock) {
			pending.addLast(owned)
			commandCount += owned.commands.size
			publishLocked()
		}
	}

	/** Takes every queued batch, whole and in posting order; an empty list when nothing is queued. */
	fun drain(): List<LowLevelBatch> =
		synchronized(lock) {
			val number = publishedDrain.value.number + 1
			if (pending.isEmpty()) {
				publishedDrain.value = DrainedDepth(number, QueueDepth.EMPTY)
				emptyList()
			} else {
				publishedDrain.value = DrainedDepth(number, QueueDepth.of(commandCount, pending.first().observedTick))
				val taken = pending.toList()
				pending.clear()
				commandCount = 0
				publishLocked()
				taken
			}
		}

	/** The number of queued commands (not batches); a hint only, it may change at once. */
	fun approximateSize(): Int = synchronized(lock) { commandCount }

	/**
	 * The number of queued batches, read without taking them (Issue #1482, fix round 1): the undrained cycles of a
	 * run end. Exact on the thread that drains, between two drains.
	 */
	fun pendingBatches(): Int = synchronized(lock) { pending.size }

	/**
	 * The cycles of the queued batches, read without taking them (Issue #1619, review thread 3): a run end counts a
	 * cycle with a queued batch and a held SEMI_AUTO row once. Exact on the thread that drains, between two drains.
	 */
	fun pendingCycleIds(): Set<Long> = synchronized(lock) { pending.mapTo(LinkedHashSet()) { it.cycleId } }

	/** Publishes the queue's depth as one value; the caller holds the lock. */
	private fun publishLocked() {
		publishedDepth.value = QueueDepth.of(commandCount, pending.firstOrNull()?.observedTick ?: QueueDepth.NONE)
	}
}
