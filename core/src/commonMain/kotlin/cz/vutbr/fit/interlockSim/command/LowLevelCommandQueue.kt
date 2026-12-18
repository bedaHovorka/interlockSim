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
 * Nothing is wired into a run yet: until #1483 removes `ActuatorCommandQueue`, an arm drains exactly one
 * of the two queues (#1480 wires this one).
 *
 * - **Published depth** (Issue #1624, ruling D5): [published] is one immutable [QueueDepth] (the waiting commands
 *   and O of the oldest waiting batch together), written through one atomic reference inside the lock after each
 *   post and drain and read without it: a single atomic load that never waits on a producer and never pairs a count
 *   of one moment with an O of another. The dispatcher dock's gauge reads it at the control step; nothing in a
 *   simulation, planner or drain decision reads it.
 *
 * @since Issue #1478 (Goal 9B SP5.5)
 */
class LowLevelCommandQueue {
	private val lock = SynchronizedObject()
	private val pending = ArrayDeque<LowLevelBatch>()
	private var commandCount = 0
	private val publishedDepth = atomic(QueueDepth.EMPTY)

	/**
	 * The queued commands (not batches) and O of the oldest queued batch, as the last post or drain published them
	 * under the lock; one atomic load, read without the lock (Issue #1624).
	 */
	val published: QueueDepth get() = publishedDepth.value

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
			if (pending.isEmpty()) {
				emptyList()
			} else {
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

	/** Publishes the queue's depth as one value; the caller holds the lock. */
	private fun publishLocked() {
		publishedDepth.value = QueueDepth.of(commandCount, pending.firstOrNull()?.observedTick ?: QueueDepth.NONE)
	}
}
