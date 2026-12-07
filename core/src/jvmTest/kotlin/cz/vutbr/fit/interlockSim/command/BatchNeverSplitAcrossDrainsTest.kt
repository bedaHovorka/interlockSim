/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP5.5 (#1478), the queue half of `BatchNeverSplitAcrossDrainsTest` (command-model ADR part 1
 * §2, requirement 3): one batch enters the low-level queue in one call, and a drain never splits it.
 * #1480 adds the run half, through the translator and the control-step drain.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class BatchNeverSplitAcrossDrainsTest {
	private val producers = 4
	private val batchesPerProducer = 400

	/** Batch sizes from 1 to 7, so a split would show as a short or a long batch. */
	private fun batchOf(
		producer: Int,
		index: Int
	): LowLevelBatch =
		LowLevelBatch(
			cycleId = producer * 1_000_000L + index,
			observedTick = 1L,
			snapshotTick = 1L,
			commands =
				List(1 + (producer + index) % 7) { i ->
					LowLevelCommand.AdmitTrain("$producer:$index:$i", ActionAuthor.LLM, parentSeq = i.toLong())
				}
		)

	@Test
	fun `every drained batch is the whole posted batch, and it is drained by exactly one drain`() {
		val queue = LowLevelCommandQueue()
		val start = CountDownLatch(1)
		val done = CountDownLatch(producers)
		val workers =
			(0 until producers).map { p ->
				thread(name = "batch-producer-$p") {
					start.await()
					repeat(batchesPerProducer) { b -> queue.post(batchOf(p, b)) }
					done.countDown()
				}
			}

		val drains = mutableListOf<List<LowLevelBatch>>()
		start.countDown()
		while (done.count > 0L) {
			drains += queue.drain()
		}
		workers.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
		drains += queue.drain()

		val drainsByCycle = mutableMapOf<Long, Int>()
		drains.forEach { drain ->
			drain.forEach { batch ->
				drainsByCycle.merge(batch.cycleId, 1, Int::plus)
				val producer = (batch.cycleId / 1_000_000L).toInt()
				val index = (batch.cycleId % 1_000_000L).toInt()
				assertThat(batch, name = "batch ${batch.cycleId} drained whole").isEqualTo(batchOf(producer, index))
			}
		}
		assertThat(drainsByCycle.size).isEqualTo(producers * batchesPerProducer)
		assertThat(drainsByCycle.values.all { it == 1 }, name = "each batch in exactly one drain").isTrue()
	}

	@Test
	fun `a batch posted in one call is drained as one batch`() {
		val queue = LowLevelCommandQueue()
		val batch = batchOf(producer = 0, index = 6)

		queue.post(batch)
		val drained = queue.drain()

		assertThat(drained.size).isEqualTo(1)
		assertThat(drained.single()).isEqualTo(batch)
	}
}
