/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP5.5 (#1478): the producer/consumer scaffolding the low-level queue's concurrency tests share,
 * so both tests count down, fail and time out through one robust implementation.
 */
package cz.vutbr.fit.interlockSim.command

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The wall-clock bound the two low-level queue concurrency tests share, in seconds: each test's JUnit
 * `@Timeout` net above it, and the deadline of the drain loop of [drainWhileProducersPost] inside it.
 */
internal const val LOW_LEVEL_QUEUE_CONCURRENCY_TEST_TIMEOUT_SECONDS = 60L

/**
 * Posts from [producerCount] producer threads against [queue] while the caller's thread drains it, and
 * returns the batches of every non-empty drain in drain order, plus the final drain after the producers
 * are joined. The caller keeps its assertions; the harness keeps the concurrency plumbing, once, so the
 * tests cannot drift apart in their failure handling.
 *
 * Robustness both concurrency tests inherit from it (the PR #1565 review finding):
 * - each producer's body runs in a `try`/`finally` with `CountDownLatch.countDown()` in the `finally`,
 *   so a producer that throws never spins the drain loop forever;
 * - the first throwable a producer throws is rethrown on the test thread after the producers are joined,
 *   so the test fails with the real cause instead of the default uncaught handler's stderr copy;
 * - the drain loop is bounded by a [LOW_LEVEL_QUEUE_CONCURRENCY_TEST_TIMEOUT_SECONDS] s wall-clock
 *   deadline, so even without JUnit's `@Timeout` net no run can hang here; the failure names the
 *   producers that are still running;
 * - the producers are daemons, so workers a deadline failure strands cannot keep the test JVM alive.
 *
 * An empty drain result contributes no batch, so the returned list grows only by what producers posted.
 */
internal fun drainWhileProducersPost(
	queue: LowLevelCommandQueue,
	producerCount: Int,
	threadNamePrefix: String,
	producerBody: (producer: Int) -> Unit
): List<LowLevelBatch> {
	val start = CountDownLatch(1)
	val done = CountDownLatch(producerCount)
	val producerFailure = AtomicReference<Throwable>()
	val producers =
		(0 until producerCount).map { p ->
			thread(name = "$threadNamePrefix-$p", isDaemon = true) {
				start.await()
				try {
					producerBody(p)
				} catch (t: Throwable) {
					producerFailure.compareAndSet(null, t)
				} finally {
					done.countDown()
				}
			}
		}

	val drained = mutableListOf<LowLevelBatch>()
	start.countDown()
	val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOW_LEVEL_QUEUE_CONCURRENCY_TEST_TIMEOUT_SECONDS)
	while (done.count > 0L) {
		drained += queue.drain()
		if (System.nanoTime() >= deadlineNanos) {
			val stillRunning = producers.filter { it.isAlive }.map { it.name }
			producerFailure.get()?.let { throw it }
			error(
				"The drain loop did not see all $producerCount producers finish within " +
					"$LOW_LEVEL_QUEUE_CONCURRENCY_TEST_TIMEOUT_SECONDS s; still running: $stillRunning"
			)
		}
	}
	producers.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
	drained += queue.drain()
	producerFailure.get()?.let { throw it }
	return drained
}
