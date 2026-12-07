/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP5.5 (#1478): several producer threads post to the low-level queue while one consumer
 * drains it; every command is drained exactly once, in per-producer order.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LowLevelCommandQueueConcurrencyTest {
	private val producers = 6
	private val batchesPerProducer = 500
	private val commandsPerBatch = 3

	/** Producer p posts batch b as cycle id p * 1_000_000 + b; its commands name the train "p:b:i". */
	private fun batchOf(
		producer: Int,
		index: Int
	): LowLevelBatch =
		LowLevelBatch(
			cycleId = producer * 1_000_000L + index,
			observedTick = 1L,
			snapshotTick = 1L,
			commands =
				List(commandsPerBatch) { i ->
					LowLevelCommand.AdmitTrain("$producer:$index:$i", ActionAuthor.LLM, parentSeq = i.toLong())
				}
		)

	@Test
	fun `every command posted by several producers is drained exactly once, in per-producer order`() {
		val queue = LowLevelCommandQueue()
		val start = CountDownLatch(1)
		val done = CountDownLatch(producers)
		val workers =
			(0 until producers).map { p ->
				thread(name = "producer-$p") {
					start.await()
					repeat(batchesPerProducer) { b -> queue.post(batchOf(p, b)) }
					done.countDown()
				}
			}

		val drained = mutableListOf<LowLevelBatch>()
		start.countDown()
		while (done.count > 0L) {
			drained += queue.drain()
		}
		workers.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
		drained += queue.drain()

		val trains = drained.flatMap { batch -> batch.commands.map { (it as LowLevelCommand.AdmitTrain).train } }
		assertThat(trains.size).isEqualTo(producers * batchesPerProducer * commandsPerBatch)
		assertThat(trains.toSet().size, name = "no command drained twice").isEqualTo(trains.size)
		(0 until producers).forEach { p ->
			val ofProducer = drained.filter { it.cycleId / 1_000_000L == p.toLong() }.map { it.cycleId % 1_000_000L }
			assertThat(ofProducer, name = "batches of producer $p in posting order")
				.containsExactly(*(0L until batchesPerProducer.toLong()).toList().toTypedArray())
		}
		assertThat(queue.approximateSize() == 0, name = "queue empty after the last drain").isTrue()
	}
}
