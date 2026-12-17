/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHarness
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingThread
import kotlinx.coroutines.awaitCancellation
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * [DispatcherRuntime] (Issue #1585, PR 1): the host-owned lifecycle of the dispatcher thread. The waits below are
 * conditions (latches, joins, barrier acquires); [GUARD_SECONDS] is only a deadlock guard.
 */
@DisplayName("DispatcherRuntime — start, stop and the end of the dispatcher thread (#1585)")
@Timeout(value = DispatcherRuntimeTest.GUARD_SECONDS * 2, unit = TimeUnit.SECONDS)
class DispatcherRuntimeTest {
	/** The injected executor: records each thread it builds, as the production factory would build it. */
	private class RecordingThreads : (String, Runnable) -> Thread {
		val threads = CopyOnWriteArrayList<Thread>()

		override fun invoke(
			name: String,
			body: Runnable
		): Thread = Thread(body, name).apply { isDaemon = true }.also { threads += it }

		fun joinAll() =
			threads.forEach {
				it.join(GUARD_MILLIS)
				check(!it.isAlive) { "${it.name} still alive" }
			}
	}

	/** The injected executor: records each thread it builds, but its start fails, as a starved native spawn. */
	private class UnstartableThreads : (String, Runnable) -> Thread {
		val threads = CopyOnWriteArrayList<Thread>()

		override fun invoke(
			name: String,
			body: Runnable
		): Thread =
			object : Thread(body, name) {
				override fun start() {
					throw RuntimeException("the driver thread cannot start")
				}
			}.apply { isDaemon = true }.also { threads += it }
	}

	@Test
	fun `start runs the driver action on its own thread named for the dispatcher`() {
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		val ranOn = CountDownLatch(1)
		var threadName: String? = null
		runtime.install { threadName = Thread.currentThread().name.also { ranOn.countDown() } }

		runtime.start()

		assertThat(ranOn.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "driver action ran").isTrue()
		runtime.stop()
		threads.joinAll()
		assertThat(threads.threads.map { it.name }).containsExactly(DispatcherRuntime.DRIVER_THREAD_NAME)
		// With coroutine debugging on, runBlocking appends " @coroutine#n" to the thread's name.
		assertThat(
			threadName?.startsWith(DispatcherRuntime.DRIVER_THREAD_NAME) == true,
			name = "action on the driver thread"
		).isTrue()
	}

	@Test
	fun `the runtime's own flag is down before start, up while it runs and down after stop`() {
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		val sawActive = CountDownLatch(1)
		runtime.install {
			if (runtime.isActive) sawActive.countDown()
			awaitCancellation()
		}
		assertThat(runtime.isActive, name = "before start").isFalse()

		runtime.start()

		assertThat(sawActive.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "active on the driver thread").isTrue()
		runtime.stop()
		assertThat(runtime.isActive, name = "after stop").isFalse()
		threads.joinAll()
	}

	@Test
	fun `a second start throws, as a second run of a kDisco Simulation does`() {
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		runtime.install {}
		runtime.start()
		runtime.stop()

		assertFailure { runtime.start() }.isInstanceOf(IllegalStateException::class)
		threads.joinAll()
		assertThat(threads.threads.size == 1, name = "one driver thread over both starts").isTrue()
	}

	@Test
	fun `a stop before start is not lost - the start then runs no driver thread`() {
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		runtime.install { error("must not run") }

		runtime.stop()
		runtime.start()

		assertThat(threads.threads, name = "driver threads built").isEmpty()
		assertThat(runtime.isActive).isFalse()
	}

	@Test
	fun `stop cancels a driver action suspended in a call, as an LLM call in flight`() {
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		val inCall = CountDownLatch(1)
		val cancelled = CountDownLatch(1)
		runtime.install {
			try {
				inCall.countDown()
				awaitCancellation()
			} finally {
				cancelled.countDown()
			}
		}
		runtime.start()
		check(inCall.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "driver never entered its call" }

		runtime.stop()

		assertThat(cancelled.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "the call was cancelled").isTrue()
		threads.joinAll()
	}

	@Test
	fun `a dead driver never leaves the simulation thread in the control-step barrier`() {
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		val barrier = Semaphore(0)
		runtime.install(controlStepBarrier = barrier) { error("the driver dies") }

		runtime.start()
		threads.joinAll()

		// Every later control step passes too: the barrier is open for the rest of the run, not released once.
		repeat(CONTROL_STEPS_AFTER_DEATH) { step ->
			assertThat(barrier.tryAcquire(GUARD_SECONDS, TimeUnit.SECONDS), name = "control step $step passes").isTrue()
		}
		runtime.stop()
	}

	@Test
	fun `a driver thread that cannot start fails safe - the barrier opens and the start is consumed`() {
		val threads = UnstartableThreads()
		val runtime = DispatcherRuntime(threads)
		val barrier = Semaphore(0)
		runtime.install(controlStepBarrier = barrier) { error("must not run") }

		val startFailure = runCatching { runtime.start() }.exceptionOrNull()
		repeat(CONTROL_STEPS_AFTER_DEATH) { step ->
			assertThat(barrier.tryAcquire(GUARD_SECONDS, TimeUnit.SECONDS), name = "control step $step passes").isTrue()
		}
		assertThat(startFailure, name = "the failed start is not rethrown").isNull()
		assertThat(runtime.isActive, name = "flag down after the failed start").isFalse()
		assertThat(threads.threads.size, name = "one driver thread was built").isEqualTo(1)
		assertFailure { runtime.start() }.isInstanceOf(IllegalStateException::class)
	}

	@Test
	@Timeout(value = GUARD_SECONDS, unit = TimeUnit.SECONDS)
	fun `a lock-step control step of a runtime never started fails instead of waiting`() {
		val runtime = DispatcherRuntime(RecordingThreads())
		runtime.install(controlStepBarrier = Semaphore(0)) { error("must not run") }

		assertFailure { runtime.awaitControlStep() }.isInstanceOf(IllegalStateException::class)
	}

	@Test
	@Timeout(value = GUARD_SECONDS, unit = TimeUnit.SECONDS)
	fun `a lock-step control step of a running runtime waits for the driver's cycle`() {
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		val barrier = Semaphore(0)
		runtime.install(controlStepBarrier = barrier) {
			barrier.release()
			awaitCancellation()
		}
		runtime.start()

		runtime.awaitControlStep()

		runtime.stop()
		threads.joinAll()
	}

	@Test
	fun `a control step without a lock-step barrier never waits, started or not`() {
		val runtime = DispatcherRuntime(RecordingThreads())
		runtime.install {}

		runtime.awaitControlStep()
	}

	@Test
	fun `the runtime brackets the driver with a routing run and stops the routing thread when it ends`() {
		RoutingHarness().use { harness ->
			val threads = RecordingThreads()
			val runtime = DispatcherRuntime(threads)
			val routingAlive = CountDownLatch(1)
			runtime.install(routed = harness.pipeline) {
				if (harness.pipeline.routingThread.isAlive) routingAlive.countDown()
				awaitCancellation()
			}

			runtime.start()
			assertThat(routingAlive.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "routing thread ran").isTrue()
			runtime.stop()
			threads.joinAll()

			assertThat(harness.pipeline.current.closed, name = "routing run closed").isTrue()
			assertThat(liveThreadNamed(RoutingThread.THREAD_NAME), name = "routing thread alive").isFalse()
		}
	}

	internal companion object {
		const val GUARD_SECONDS = 10L
		const val GUARD_MILLIS = GUARD_SECONDS * 1_000L
		private const val CONTROL_STEPS_AFTER_DEATH = 3

		fun liveThreadNamed(name: String): Boolean =
			Thread.getAllStackTraces().keys.any { it.isAlive && it.name.startsWith(name) }
	}
}
