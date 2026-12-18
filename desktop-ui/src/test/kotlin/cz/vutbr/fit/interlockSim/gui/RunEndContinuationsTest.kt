/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.any
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * What waits for a run's STOPPED in the GUI (Issue #1586 teardown rule): headless, with the fallback timer replaced
 * by a hand-fired one, so the tests assert the order and the log, never elapsed time.
 */
@DisplayName("RunEndContinuations: what waits for a run's STOPPED (Issue #1586)")
class RunEndContinuationsTest {
	private val logger = LoggerFactory.getLogger(RunEndContinuations::class.java) as Logger
	private val appender = ListAppender<ILoggingEvent>()
	private val events = mutableListOf<String>()
	private val timers = mutableListOf<Pair<Int, () -> Unit>>()
	private val continuations =
		RunEndContinuations(fallbackMillis = { FALLBACK_MILLIS }, schedule = { delay, action -> timers += delay to action })

	@BeforeEach
	fun attach() {
		appender.start()
		logger.addAppender(appender)
	}

	@AfterEach
	fun detach() {
		logger.detachAppender(appender)
	}

	private fun close() {
		continuations.closeAfterRun(stop = { events += "stop" }, close = { events += "close" }, exit = { events += "exit" })
	}

	@Test
	fun `no run in flight closes and exits at once, with no timer`() {
		close()

		assertThat(events).containsExactly("close", "exit")
		assertThat(timers.size, "timers").isEqualTo(0)
	}

	@Test
	fun `a run in flight is stopped, and closed and exited only after its STOPPED, once`() {
		continuations.runStarted()

		close()
		assertThat(events).containsExactly("stop")

		events += "run JSON" // what the STOPPED handler does before it calls stopped()
		continuations.stopped()
		timers.single().second.invoke() // the fallback fires late: nothing more

		assertThat(events).containsExactly("stop", "run JSON", "close", "exit")
		assertThat(timers.single().first, "fallback delay").isEqualTo(FALLBACK_MILLIS)
	}

	@Test
	fun `no STOPPED within the fallback - WARN, exit without close or run JSON, and a late STOPPED adds nothing`() {
		continuations.runStarted()
		close()

		timers.single().second.invoke()
		continuations.stopped()

		assertThat(events).containsExactly("stop", "exit")
		assertThat(appender.list).any {
			it.transform { e -> e.level == Level.WARN && e.formattedMessage.contains("without its run JSON") }.isTrue()
		}
	}

	@Test
	fun `a replaced context is closed only after the run's STOPPED, in order`() {
		continuations.runStarted()
		continuations.whenStopped { events += "close old context" }
		continuations.whenStopped { events += "second" }

		assertThat(events.isEmpty(), "nothing before STOPPED").isTrue()
		assertThat(continuations.inFlight, "in flight").isTrue()

		continuations.stopped()

		assertThat(events).containsExactly("close old context", "second")
		assertThat(continuations.inFlight, "in flight after STOPPED").isFalse()
	}

	@Test
	fun `a failing waiting action is logged and the next still runs, and exit runs when close throws`() {
		continuations.runStarted()
		continuations.whenStopped { error("injected by the test") }
		continuations.closeAfterRun(stop = {}, close = { error("close failed, injected") }, exit = { events += "exit" })

		continuations.stopped()

		assertThat(events).containsExactly("exit")
		assertThat(appender.list).any { it.transform { e -> e.level == Level.ERROR }.isTrue() }
	}

	private companion object {
		const val FALLBACK_MILLIS = 11_000
	}
}
