/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Simulation Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * Issue #1050 review round: a by-train release must surface a deferred (partial) release in its log
 * ([logRouteRelease]), so a partly-kept route is visible where no rendered outcome is read. The tool-driven
 * decision helper that called it retired in Issue #1634; every applier logs through [logRouteRelease].
 *
 * The sim test config keeps the root logger at WARN, so this test attaches a [ListAppender]
 * to the root logger and raises its level itself — the same pattern as
 * `StartSignalOfRouteFromSignalTest`.
 */
@DisplayName("logRouteRelease surfaces a deferred ReleaseRoute (Issue #1050 review round)")
class RouteCommandLogsReleaseRouteTest {
	private val logger: Logger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private lateinit var appender: ListAppender<ILoggingEvent>

	// Restored in tearDown: a fixed level would leak into later test classes in the same JVM.
	private var originalLevel: Level? = null

	@BeforeEach
	fun setUp() {
		appender = ListAppender<ILoggingEvent>().also { it.start() }
		originalLevel = logger.level
		logger.level = Level.DEBUG
		logger.addAppender(appender)
	}

	@AfterEach
	fun tearDown() {
		logger.detachAppender(appender)
		logger.level = originalLevel
	}

	private fun log(release: RouteRelease) = logRouteRelease("unit-test", "T-087", release)

	@Test
	fun `a deferred release is logged as partly released with its kept blocks (Issue 1050)`() {
		val release = RouteRelease(anyReleased = true, deferredBlockIds = listOf("k1"))

		log(release)

		val messages = appender.list.map { it.formattedMessage }
		assertThat(
			messages.any { "only partly released" in it && "k1" in it },
			"the deferred release must be logged with its kept block"
		).isTrue()
	}

	@Test
	fun `a refused release is logged as refused with its denial, not as partly released (Issue 1258)`() {
		val denial = Denial.Plain(DenialCode.RELEASE_REFUSED, "refused at swX; clears only when the train moves")
		val release =
			RouteRelease(anyReleased = true, deferredBlockIds = listOf("k1"), changedState = false, refused = denial)

		log(release)

		val messages = appender.list.map { it.formattedMessage }
		assertThat(
			messages.any {
				it.startsWith("unit-test: ReleaseRoute train 'T-087' refused") &&
					"RELEASE_REFUSED" in it &&
					"clears only when the train moves" in it
			},
			"the refusal must be logged with its denial"
		).isTrue()
		assertThat(messages.none { "only partly released" in it }, "a refusal is not a partial release").isTrue()
	}

	@Test
	fun `a release with nothing kept back logs no partial-release line (Issue 1050)`() {
		val release = RouteRelease(anyReleased = true, deferredBlockIds = emptyList())

		log(release)

		val messages = appender.list.map { it.formattedMessage }
		assertThat(messages.none { "only partly released" in it }, "no partial-release line expected").isTrue()
	}

	@Test
	fun `a release of a train without a reservation is a logged no-op (Issue 1050)`() {
		val release = RouteRelease(anyReleased = false, deferredBlockIds = emptyList())

		log(release)

		val messages = appender.list.map { it.formattedMessage }
		assertThat(
			messages.any { "held no reservation" in it },
			"the no-op must be logged for the tool-driven caller"
		).isTrue()
		assertThat(
			messages.none { "only partly released" in it },
			"an empty deferral must not be logged as partial"
		).isTrue()
	}
}
