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
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

@Timeout(LOW_LEVEL_QUEUE_CONCURRENCY_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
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
		val drained =
			drainWhileProducersPost(queue, producerCount = producers, threadNamePrefix = "producer") { p ->
				repeat(batchesPerProducer) { b -> queue.post(batchOf(p, b)) }
			}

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

	/**
	 * Issue #1624 (ruling D5, test 2): the published counters are read by a third thread while the producers post,
	 * without waiting on the lock; once the producers are done they match the locked figures and the head batch.
	 */
	@Test
	fun `the published counters match the queue at quiescence and are read while producers post`() {
		val queue = LowLevelCommandQueue()
		val start = CountDownLatch(1)
		val readerStop = AtomicBoolean(false)
		val reads = AtomicLong(0L)
		val reader =
			thread(name = "counter-reader", isDaemon = true) {
				while (!readerStop.get()) {
					check(queue.waitingCommands >= 0)
					check(queue.oldestObservedTick >= LowLevelCommandQueue.NONE)
					reads.incrementAndGet()
				}
			}
		val posters =
			(0 until producers).map { p ->
				thread(name = "counter-producer-$p", isDaemon = true) {
					start.await()
					repeat(batchesPerProducer) { b ->
						queue.post(batchOf(p, b).copy(observedTick = 10L + b, snapshotTick = 10L + b))
					}
				}
			}
		start.countDown()
		posters.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
		readerStop.set(true)
		reader.join(TimeUnit.SECONDS.toMillis(30))

		assertThat(reader.isAlive, name = "reader ended").isEqualTo(false)
		assertThat(reads.get() > 0L, name = "the reader read during the posts").isTrue()
		assertThat(queue.waitingCommands).isEqualTo(queue.approximateSize())
		assertThat(queue.waitingCommands).isEqualTo(producers * batchesPerProducer * commandsPerBatch)
		val publishedOldest = queue.oldestObservedTick
		val head = queue.drain().first()
		assertThat(publishedOldest, name = "published O = head O").isEqualTo(head.observedTick)
		assertThat(head.observedTick, name = "head O").isEqualTo(10L)
		assertThat(queue.waitingCommands, name = "after the drain").isEqualTo(0)
		assertThat(queue.oldestObservedTick, name = "after the drain").isEqualTo(LowLevelCommandQueue.NONE)
	}
}
