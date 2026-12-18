/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.UnsynchronizedAppenderBase
import cz.vutbr.fit.interlockSim.exceptions.Severity
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val logger = KotlinLogging.logger {}

/**
 * The run-scoped FATAL capture (Issue #1625, ruling of kotlin-tech-lead 2026-12-12): a Logback appender started and
 * stopped by the run, matching `FatalExceptionScanner.FATAL_MARKER_PATTERN`.
 */
@DisplayName("RunFatalCapture counts the FATAL SimulationExceptions a run logs (#1625)")
class RunFatalCaptureTest {
	private val capture = RunFatalCapture()

	@AfterEach
	fun stopCapture() {
		capture.stop()
	}

	@Test
	fun `a capture that never started measured nothing`() {
		logger.error(fatal("before any start")) { "a FATAL logged while no capture runs" }

		assertThat(capture.snapshot().count, name = "count").isNull()
		assertThat(capture.snapshot().firstMessage, name = "first message").isNull()
	}

	@Test
	fun `a started capture with no FATAL counts zero`() {
		capture.start()
		capture.bound { logger.error(IllegalStateException("not a simulation exception")) { "an error that is no FATAL" } }

		assertThat(capture.snapshot().count, name = "count").isEqualTo(0L)
		assertThat(capture.snapshot().firstMessage, name = "first message").isNull()
	}

	@Test
	fun `a FATAL logged with its throwable is counted with its text as the first message`() {
		capture.start()
		val failure = fatal("Fault injected into process T-fault")
		capture.bound {
			logger.error(failure) { "Simulation process T-fault failed; ending the run" }
			logger.warn(fatal("second")) { "another one" }
		}

		assertThat(capture.snapshot().count, name = "count").isEqualTo(2L)
		assertThat(capture.snapshot().firstMessage, name = "first message").isEqualTo(failure.toString())
	}

	@Test
	fun `a FATAL written into the message text is counted once per log event`() {
		capture.start()
		val failure = fatal("pathToSemaphore null")
		capture.bound { logger.warn(failure) { "caught $failure" } }

		assertThat(capture.snapshot().count, name = "count").isEqualTo(1L)
		assertThat(capture.snapshot().firstMessage, name = "first message").isEqualTo("caught $failure")
	}

	@Test
	fun `a FATAL only in the cause of the logged throwable is counted`() {
		capture.start()
		val cause = fatal("inner")
		capture.bound { logger.error(RuntimeException("wrapper", cause)) { "wrapped failure" } }

		assertThat(capture.snapshot().count, name = "count").isEqualTo(1L)
		assertThat(capture.snapshot().firstMessage, name = "first message").isEqualTo(cause.toString())
	}

	@Test
	fun `a FATAL logged by a thread created in the run that ended before the read is counted`() {
		capture.start()
		capture.bound {
			val worker = Thread({ logger.error(fatal("from a worker")) { "worker failure" } }, "fatal-capture-test-worker")
			worker.start()
			worker.join()
		}

		assertThat(capture.snapshot().count, name = "count").isEqualTo(1L)
	}

	@Test
	fun `a FATAL logged after the stop is not counted and the count stays readable`() {
		capture.start()
		capture.bound {
			logger.error(fatal("during the run")) { "in the run" }
			capture.stop()
			logger.error(fatal("after the run")) { "after the run" }
		}

		assertThat(capture.snapshot().count, name = "count").isEqualTo(1L)
	}

	@Test
	fun `a second start keeps the count of the first`() {
		capture.start()
		capture.bound { logger.error(fatal("first")) { "first" } }
		capture.start()

		assertThat(capture.snapshot().count, name = "count").isEqualTo(1L)
	}

	@Test
	fun `a start after a stop begins a new run with a fresh count and a fresh token`() {
		capture.start()
		val release = CountDownLatch(1)
		val logged = CountDownLatch(1)
		val firstRunThread =
			capture.bound {
				logger.error(fatal("first run")) { "first run" }
				Thread({
					release.await()
					logger.error(fatal("from the first run's thread")) { "first run's late failure" }
					logged.countDown()
				}, "fatal-capture-first-run").also { it.start() }
			}
		capture.stop()

		capture.start()
		capture.bound {
			release.countDown()
			logged.await()
			logger.error(fatal("second run")) { "second run" }
		}
		firstRunThread.join()

		assertThat(capture.snapshot().count, name = "count of the second run").isEqualTo(1L)
		assertThat(capture.snapshot().firstMessage, name = "first message of the second run")
			.isEqualTo(fatal("second run").toString())
	}

	@Test
	fun `a FATAL logged outside the run's threads is not counted`() {
		capture.start()
		val outsider = Thread({ logger.error(fatal("from an outsider")) { "outsider failure" } }, "fatal-capture-outsider")
		outsider.start()
		outsider.join()
		logger.error(fatal("from the test thread, unbound")) { "unbound failure" }

		assertThat(capture.snapshot().count, name = "count").isEqualTo(0L)
	}

	@Test
	fun `a thread that carries another capture's token is not counted`() {
		val other = RunFatalCapture()
		val release = CountDownLatch(1)
		val logged = CountDownLatch(1)
		val stale =
			other.bound {
				Thread({
					release.await()
					logger.error(fatal("from an abandoned run")) { "abandoned failure" }
					logged.countDown()
				}, "fatal-capture-abandoned").also { it.start() }
			}
		capture.start()
		capture.bound {
			release.countDown()
			logged.await()
		}
		stale.join()

		assertThat(capture.snapshot().count, name = "count").isEqualTo(0L)
	}

	@Test
	fun `bound restores the token the thread had before`() {
		val other = RunFatalCapture()
		capture.start()
		other.bound {
			capture.bound { }
			logger.error(fatal("under the other token")) { "other failure" }
		}
		capture.bound { logger.error(fatal("under this token")) { "this failure" } }

		assertThat(capture.snapshot().count, name = "count").isEqualTo(1L)
	}

	@Test
	fun `the appender takes no lock per log event`() {
		capture.start()
		val root =
			(LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)

		// AppenderBase synchronizes doAppend: every thread's every event would contend while a capture is attached.
		assertThat(root.getAppender(RunFatalCapture.APPENDER_NAME), name = "appender")
			.isInstanceOf(UnsynchronizedAppenderBase::class)
	}

	@Test
	fun `a reader never sees a count of one or more without its first message`() {
		val torn = AtomicReference<RunFatalCapture.Snapshot?>(null)
		repeat(SNAPSHOT_ROUNDS) {
			val round = RunFatalCapture()
			round.start()
			val done = AtomicBoolean(false)
			val reader =
				Thread({
					while (!done.get()) {
						// One read: the count and the first message of one moment.
						val seen = round.snapshot()
						if ((seen.count ?: 0L) >= 1L && seen.firstMessage == null) torn.compareAndSet(null, seen)
					}
				}, "fatal-capture-reader").also { it.start() }
			try {
				round.bound { logger.error(fatal("round FATAL")) { "a FATAL of the round" } }
			} finally {
				done.set(true)
				reader.join()
				round.stop()
			}
			assertThat(round.snapshot().count, name = "count of the round").isEqualTo(1L)
		}

		assertThat(torn.get(), name = "a torn snapshot").isNull()
	}

	private fun fatal(message: String): SimulationException = SimulationException(Severity.FATAL, message, null, null)

	private companion object {
		const val SNAPSHOT_ROUNDS = 200
	}
}
