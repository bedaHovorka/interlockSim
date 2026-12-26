/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.any
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.awaitCancellation
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * The join of the dispatcher thread at the end of every run (Issue #1586): bounded by an injected bound, refused on
 * the EDT, and a time-out is logged at WARN and kept as the run's detail, never ignored. Latched, no sleep: the tests
 * assert the outcome and the log, never elapsed time.
 */
@DisplayName("DispatcherRuntime.join: the bounded join of the dispatcher thread (Issue #1586)")
class DispatcherRuntimeJoinTest {
	private val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private val appender = ListAppender<ILoggingEvent>()
	private val threads = CopyOnWriteArrayList<Thread>()

	@BeforeEach
	fun attach() {
		appender.start()
		rootLogger.addAppender(appender)
	}

	@AfterEach
	fun detach() {
		rootLogger.detachAppender(appender)
	}

	private fun runtime(): DispatcherRuntime =
		DispatcherRuntime { name, body -> Thread(body, name).apply { isDaemon = true }.also { threads += it } }

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `the join after a stop waits until the dispatcher thread has ended and records no time-out`() {
		val runtime = runtime()
		val cycling = CountDownLatch(1)
		runtime.install {
			cycling.countDown()
			awaitCancellation()
		}
		runtime.start()
		cycling.await()

		runtime.stop()
		assertThat(runtime.join(JOIN_BOUND_SECONDS), "joined").isTrue()

		assertThat(threads.single().isAlive, "driver thread alive").isFalse()
		assertThat(runtime.joinTimeoutSeconds, "time-out detail").isNull()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `a planner that ignores the interrupt times the join out - WARN and the bound kept as the detail`() {
		val runtime = runtime()
		val cycling = CountDownLatch(1)
		val release = Semaphore(0)
		runtime.install {
			cycling.countDown()
			release.acquireUninterruptibly() // ignores the cancel and the interrupt of the stop
		}
		runtime.start()
		cycling.await()

		runtime.stop()
		val joined = runtime.join(SHORT_BOUND_SECONDS)
		release.release()

		assertThat(joined, "joined").isFalse()
		assertThat(runtime.joinTimeoutSeconds, "time-out detail").isEqualTo(SHORT_BOUND_SECONDS)
		assertThat(appender.list).any {
			it.transform { e -> e.level == Level.WARN && e.formattedMessage.contains("did not end within") }.isTrue()
		}
		threads.single().join()
	}

	/**
	 * #1673 review: the join runs in the run's `finally` on the simulation thread, where a late Stop can leave the
	 * interrupt flag set. The join still waits to its bound, records the time-out instead of throwing, and hands the
	 * interrupt back to the caller.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `an interrupted join still waits to its bound, records the time-out and restores the interrupt flag`() {
		val runtime = runtime()
		val cycling = CountDownLatch(1)
		val release = Semaphore(0)
		runtime.install {
			cycling.countDown()
			release.acquireUninterruptibly()
		}
		runtime.start()
		cycling.await()
		runtime.stop()

		Thread.currentThread().interrupt()
		val joined = runCatching { runtime.join(SHORT_BOUND_SECONDS) }
		val interruptedAfter = Thread.interrupted()
		release.release()

		assertThat(joined.exceptionOrNull(), "thrown by the join").isNull()
		assertThat(joined.getOrNull(), "joined").isEqualTo(false)
		assertThat(runtime.joinTimeoutSeconds, "time-out detail").isEqualTo(SHORT_BOUND_SECONDS)
		assertThat(interruptedAfter, "interrupt flag restored").isTrue()
		threads.single().join()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `the join refuses the EDT`() {
		val runtime = runtime()
		var refused: Throwable? = null

		SwingUtilities.invokeAndWait { refused = runCatching { runtime.join(JOIN_BOUND_SECONDS) }.exceptionOrNull() }

		assertThat(refused).isNotNull().isInstanceOf(IllegalStateException::class)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `a runtime that never started a thread joins at once`() {
		val runtime = runtime()

		assertThat(runtime.join(JOIN_BOUND_SECONDS), "joined").isTrue()
		assertThat(runtime.joinTimeoutSeconds, "time-out detail").isNull()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `runWithDispatcher joins the dispatcher thread before it returns`() {
		val runtime = runtime()
		val cycling = CountDownLatch(1)
		runtime.install {
			cycling.countDown()
			awaitCancellation()
		}

		runWithDispatcher(runtime, JOIN_BOUND_SECONDS) { cycling.await() }

		assertThat(threads.single().isAlive, "driver thread alive after the run").isFalse()
	}

	@Test
	fun `a negative or infinite bound is refused`() {
		assertFailure { runtime().join(-1.0) }.isInstanceOf(IllegalArgumentException::class)
		assertFailure { runtime().join(Double.POSITIVE_INFINITY) }.isInstanceOf(IllegalArgumentException::class)
	}

	private companion object {
		const val JOIN_BOUND_SECONDS = 5.0
		const val SHORT_BOUND_SECONDS = 0.05
	}
}
