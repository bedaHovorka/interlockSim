/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP5.5 (#1478): the low-level queue on one thread. linuxX64 runs this file; the
 * multi-producer case is in jvmTest (`LowLevelCommandQueueConcurrencyTest`).
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isZero
import kotlin.test.Test

class LowLevelCommandQueueTest {
	private fun admit(
		train: String,
		parentSeq: Long = 0L
	): LowLevelCommand = LowLevelCommand.AdmitTrain(train, ActionAuthor.LLM, parentSeq)

	private fun batch(
		cycleId: Long,
		vararg commands: LowLevelCommand
	): LowLevelBatch = LowLevelBatch(cycleId = cycleId, observedTick = 1L, snapshotTick = 1L, commands = commands.toList())

	@Test
	fun `a drain of an empty queue returns no batch`() {
		val queue = LowLevelCommandQueue()

		assertThat(queue.drain()).isEmpty()
		assertThat(queue.approximateSize()).isZero()
	}

	@Test
	fun `a drain returns the posted batches whole and in posting order`() {
		val queue = LowLevelCommandQueue()
		val first = batch(1L, admit("T1"), admit("T2", parentSeq = 1L))
		val second = batch(2L, admit("T3"))

		queue.post(first)
		queue.post(second)

		assertThat(queue.drain()).containsExactly(first, second)
	}

	@Test
	fun `a drain empties the queue`() {
		val queue = LowLevelCommandQueue()
		queue.post(batch(1L, admit("T1")))

		queue.drain()

		assertThat(queue.drain()).isEmpty()
		assertThat(queue.approximateSize()).isZero()
	}

	@Test
	fun `the size counts commands and not batches`() {
		val queue = LowLevelCommandQueue()

		queue.post(batch(1L, admit("T1"), admit("T2")))
		queue.post(batch(2L, admit("T3")))

		assertThat(queue.approximateSize()).isEqualTo(3)
	}

	@Test
	fun `a producer that changes its list after the post does not change the queued batch`() {
		val queue = LowLevelCommandQueue()
		val commands = mutableListOf(admit("T1"))
		queue.post(LowLevelBatch(cycleId = 1L, observedTick = 1L, snapshotTick = 1L, commands = commands))

		commands += admit("T2")

		assertThat(queue.drain().single().commands).containsExactly(admit("T1"))
	}

	@Test
	fun `a batch carries the ticks O and N and N is never before O`() {
		val batch = LowLevelBatch(cycleId = 4L, observedTick = 3L, snapshotTick = 5L, commands = emptyList())

		assertThat(batch.observedTick).isEqualTo(3L)
		assertThat(batch.snapshotTick).isEqualTo(5L)
		assertFailure {
			LowLevelBatch(cycleId = 4L, observedTick = 5L, snapshotTick = 3L, commands = emptyList())
		}.isInstanceOf(IllegalArgumentException::class)
	}

	// Issue #1624 (ruling D5): the lock-free published counters beside the lock.

	private fun observed(
		cycleId: Long,
		observedTick: Long,
		vararg commands: LowLevelCommand
	): LowLevelBatch =
		LowLevelBatch(cycleId, observedTick = observedTick, snapshotTick = observedTick, commands = commands.toList())

	@Test
	fun `an empty queue publishes no waiting command and no oldest observed tick`() {
		val queue = LowLevelCommandQueue()

		assertThat(queue.published).isEqualTo(QueueDepth.EMPTY)
		assertThat(queue.published.oldestObservedTick).isEqualTo(QueueDepth.NONE)
	}

	@Test
	fun `the published depth follows the posts and the head batch's observed tick`() {
		val queue = LowLevelCommandQueue()

		queue.post(observed(1L, 4L, admit("T1"), admit("T2")))
		queue.post(observed(2L, 6L, admit("T3")))

		val published = queue.published
		assertThat(published.count, name = "waiting").isEqualTo(queue.approximateSize())
		assertThat(published, name = "3 commands, O of the head batch").isEqualTo(QueueDepth.of(3, 4L))
	}

	@Test
	fun `a drain publishes an empty queue again`() {
		val queue = LowLevelCommandQueue()
		queue.post(observed(1L, 4L, admit("T1")))

		queue.drain()

		assertThat(queue.published).isEqualTo(QueueDepth.EMPTY)
		queue.post(observed(2L, 9L, admit("T2")))
		assertThat(queue.published, name = "the next head after the drain").isEqualTo(QueueDepth.of(1, 9L))
	}

	// Issue #1624 (review thread 4): one immutable depth, never a count without an O or an O without a count.

	@Test
	fun `a queue depth with no command is EMPTY and one with commands names an O`() {
		assertThat(QueueDepth.of(0, 7L), name = "no command, an O given").isEqualTo(QueueDepth.EMPTY)
		assertFailure { QueueDepth.of(2, QueueDepth.NONE) }.isInstanceOf(IllegalArgumentException::class)
		assertFailure { QueueDepth.of(-1, 3L) }.isInstanceOf(IllegalArgumentException::class)
	}

	// Issue #1624 (review thread 2): the depth a drain took, published inside the drain's critical section.

	@Test
	fun `a drain publishes the depth it took and its number and an empty drain counts too`() {
		val queue = LowLevelCommandQueue()
		assertThat(queue.lastDrain, name = "never drained").isEqualTo(DrainedDepth.NEVER)
		queue.post(observed(1L, 4L, admit("T1"), admit("T2")))
		queue.post(observed(2L, 6L, admit("T3")))

		queue.drain()

		assertThat(queue.lastDrain, name = "the first drain").isEqualTo(DrainedDepth(1L, QueueDepth.of(3, 4L)))
		queue.drain()
		assertThat(queue.lastDrain, name = "an empty drain").isEqualTo(DrainedDepth(2L, QueueDepth.EMPTY))
	}
}
