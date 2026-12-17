/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * The dispatcher failure bound on the routing thread (Issue #1585 PR 2, closing #1574): the same bound as the
 * driver loop's ([DispatcherRuntime.FAILURE_BOUND]). A failure is an exception that escapes a routing batch;
 * [DispatcherRuntime.FAILURE_BOUND] failed batches in a row report the bound once, through the pipeline's
 * [RoutedPipeline.onFailureBound], and end the routing thread. A batch routed without a failure resets the count.
 * Each batch is handed over only after the one before was settled (a latch in the hook), never on thread timing.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RoutingThreadFailureBoundTest {
	@Test
	fun `consecutive failed batches up to the bound report it once and end the routing thread`() {
		val reports = CopyOnWriteArrayList<Throwable>()
		val reported = CountDownLatch(1)
		val failing = FailingHooks { true }
		RoutingHarness(failing).use { harness ->
			harness.pipeline.installOnFailureBound {
				reports += it
				reported.countDown()
			}

			repeat(DispatcherRuntime.FAILURE_BOUND) { index ->
				harness.handOver("T$index")
				check(failing.awaitSettled()) { "batch $index was not routed" }
			}

			assertThat(RoutingHarness.await(reported), name = "bound reported").isTrue()
			check(harness.pipeline.routingThread.awaitEnd()) { "routing thread did not end" }
			assertThat(reports).single().messageContains("routing failure")
			assertThat(harness.pipeline.routingThread.failureCount, name = "failed batches")
				.isEqualTo(DispatcherRuntime.FAILURE_BOUND.toLong())
			assertThat(harness.pipeline.routingThread.isAlive, name = "routing thread alive").isFalse()
		}
	}

	@Test
	fun `a batch routed without a failure resets the count`() {
		val reports = CopyOnWriteArrayList<Throwable>()
		// Every batch fails except the one in the middle, so no run of failures reaches the bound.
		val total = 2 * DispatcherRuntime.FAILURE_BOUND - 1
		val failing = FailingHooks { index -> index != DispatcherRuntime.FAILURE_BOUND - 1 }
		RoutingHarness(failing).use { harness ->
			harness.pipeline.installOnFailureBound { reports += it }

			repeat(total) { index ->
				harness.handOver("T$index")
				check(failing.awaitSettled()) { "batch $index was not routed" }
			}

			assertThat(reports.size, name = "bound reports").isEqualTo(0)
			assertThat(harness.pipeline.routingThread.isAlive, name = "routing thread alive").isTrue()
			harness.step()
			assertThat(harness.admitted, name = "admitted").containsExactly("T${DispatcherRuntime.FAILURE_BOUND - 1}")
		}
	}

	@Test
	fun `a JVM-level error reports the bound at once before the routing thread dies`() {
		// TSE ruling on #1669: the rethrown VirtualMachineError must not leave a run going on with no routing.
		val reports = CopyOnWriteArrayList<Throwable>()
		val reported = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforeTranslate(batch: HighLevelCycleBatch) = throw InternalError("broken JVM")
			}
		RoutingHarness(hooks).use { harness ->
			harness.pipeline.installOnFailureBound {
				reports += it
				reported.countDown()
			}

			harness.handOver("T1")

			assertThat(RoutingHarness.await(reported), name = "bound reported").isTrue()
			check(harness.pipeline.routingThread.awaitEnd()) { "routing thread did not end" }
			assertThat(reports).single().messageContains("broken JVM")
			assertThat(harness.pipeline.routingThread.failureCount, name = "failed batches").isEqualTo(1L)
		}
	}

	/** Fails the routing of the batches [fails] picks (by hand-over index) and signals each settled batch. */
	private class FailingHooks(
		private val fails: (Int) -> Boolean
	) : RoutingThreadHooks {
		private var index = 0
		private val settled = Semaphore(0)

		override fun beforeTranslate(batch: HighLevelCycleBatch) {
			val current = index++
			if (fails(current)) {
				settled.release()
				throw IllegalStateException("routing failure $current")
			}
		}

		override fun afterPost(batch: LowLevelBatch) = settled.release()

		/** Waits until the routing thread has taken (and failed or posted) one more batch. */
		fun awaitSettled(): Boolean = settled.tryAcquire(RoutingHarness.AWAIT_SECONDS, TimeUnit.SECONDS)
	}
}
