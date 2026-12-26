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
import java.util.concurrent.atomic.AtomicReference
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
	 * Issue #1624 (ruling D5, test 2; review thread 1): a third thread reads the published depth while the producers
	 * post, without waiting on the lock, and every value it loads is one true state of the queue: posts only, so the
	 * count only grows, in whole batches, and from the first post on the O of the head batch (observed at 10) stays.
	 * A failed check of the reader or a producer fails the test on the test thread; the producers start only after
	 * the reader's first read. At quiescence the depth matches the locked figures and the head batch.
	 */
	@Test
	fun `every published depth read while producers post is one true state of the queue`() {
		val queue = LowLevelCommandQueue()
		val firstRead = CountDownLatch(1)
		val readerStop = AtomicBoolean(false)
		val failure = AtomicReference<Throwable?>(null)
		val reads = AtomicLong(0L)

		fun guarded(block: () -> Unit) =
			try {
				block()
			} catch (e: Throwable) {
				failure.compareAndSet(null, e)
			}
		val reader =
			thread(name = "depth-reader", isDaemon = true) {
				guarded {
					var last = QueueDepth.EMPTY
					while (!readerStop.get()) {
						val depth = queue.published
						check(depth.count >= last.count) { "the count went down with posts only: $last then $depth" }
						check(depth.count % commandsPerBatch == 0) { "a count that splits a batch: $depth" }
						check(depth == QueueDepth.EMPTY || depth.oldestObservedTick == 10L) { "not the head's O: $depth" }
						last = depth
						reads.incrementAndGet()
						firstRead.countDown()
					}
				}
			}
		assertThat(firstRead.await(30, TimeUnit.SECONDS), name = "the reader read before the posts").isTrue()
		val posters =
			(0 until producers).map { p ->
				thread(name = "depth-producer-$p", isDaemon = true) {
					guarded {
						repeat(batchesPerProducer) { b ->
							queue.post(batchOf(p, b).copy(observedTick = 10L + b, snapshotTick = 10L + b))
						}
					}
				}
			}
		posters.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
		readerStop.set(true)
		reader.join(TimeUnit.SECONDS.toMillis(30))

		failure.get()?.let { throw it }
		assertThat(reader.isAlive, name = "reader ended").isEqualTo(false)
		assertThat(reads.get() > 0L, name = "the reader read during the posts").isTrue()
		val published = queue.published
		assertThat(published.count).isEqualTo(queue.approximateSize())
		assertThat(published.count).isEqualTo(producers * batchesPerProducer * commandsPerBatch)
		val head = queue.drain().first()
		assertThat(published.oldestObservedTick, name = "published O = head O").isEqualTo(head.observedTick)
		assertThat(head.observedTick, name = "head O").isEqualTo(10L)
		assertThat(queue.published, name = "after the drain").isEqualTo(QueueDepth.EMPTY)
	}
}
