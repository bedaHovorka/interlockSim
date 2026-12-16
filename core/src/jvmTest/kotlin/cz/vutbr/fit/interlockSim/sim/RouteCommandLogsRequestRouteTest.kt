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
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import java.util.stream.Stream

/**
 * Issue #1066 review round (PR #1082): every [RouteRequestResult] branch of a V1 route request must produce
 * its own log line ([logRequestRouteResult]; the tool-driven decision helper that called it retired in #1634). The sealed hierarchy
 * gained [RouteRequestResult.DivergesFromHeldRoute] in this PR, and Sonar's new-code report
 * showed none of the `when` branches in `logRequestRouteResult` were exercised by tests at all —
 * only indirectly through integration runs that do not assert on log output.
 *
 * Each case feeds one result subtype to [logRequestRouteResult] and asserts the
 * distinctive fragment of that branch's message, so a branch that silently stops logging (or
 * logs a fragment that a caller greps for) fails here. The sim test config keeps the root
 * logger at WARN, so this test attaches a [ListAppender] to the root logger and raises its
 * level itself — the same pattern as [RouteCommandLogsReleaseRouteTest].
 */
@DisplayName("logRequestRouteResult logs every RouteRequestResult branch (Issue #1066 review round)")
class RouteCommandLogsRequestRouteTest {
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

	@ParameterizedTest(name = "{0}")
	@MethodSource("resultsAndExpectedFragments")
	fun `every result branch produces its own log line`(
		result: RouteRequestResult,
		expectedFragment: String
	) {
		logRequestRouteResult("unit-test", "T-1082", "zA", "doB1", result)

		val messages = appender.list.map { it.formattedMessage }
		assertThat(
			messages.any { expectedFragment in it },
			"expected a log line containing \"$expectedFragment\""
		).isTrue()
	}

	companion object {
		/**
		 * One row per [RouteRequestResult] subtype: the result the actuator returns, and a
		 * fragment only that branch's log line contains. Kept in the same order as the
		 * `when` in `logRequestRouteResult` so a missing row is easy to spot in review.
		 */
		@JvmStatic
		fun resultsAndExpectedFragments(): Stream<Arguments> =
			Stream.of(
				Arguments.of(RouteRequestResult.Reserved("T-1082", 3), "reserved 3 block(s) for T-1082"),
				Arguments.of(
					RouteRequestResult.AllPathsBlocked(2),
					"all paths blocked for T-1082 (zA → doB1); attempted: 2"
				),
				Arguments.of(
					RouteRequestResult.Conflict("k1", "other-train"),
					"conflict for T-1082 — block 'k1' owned by 'other-train'"
				),
				Arguments.of(RouteRequestResult.NoRouteExists("zA", "doB1"), "no route exists zA → doB1 for T-1082"),
				Arguments.of(
					RouteRequestResult.UnresolvedEndpoint("zA"),
					"unresolved endpoint 'zA' for T-1082 (zA → doB1)"
				),
				Arguments.of(
					RouteRequestResult.OriginNotContiguous("zA", "zA bounds no block the train holds"),
					"origin not contiguous for T-1082 — zA bounds no block the train holds"
				),
				Arguments.of(
					RouteRequestResult.GeometricallyImpossible("start signal zA faces away"),
					"geometrically impossible for T-1082 — start signal zA faces away"
				),
				Arguments.of(
					RouteRequestResult.DivergesFromHeldRoute("doB2", "new path starts at zA but the stored path ends at doB2"),
					"diverges from the held route for T-1082 (held target doB2) — " +
						"new path starts at zA but the stored path ends at doB2"
				),
				Arguments.of(
					RouteRequestResult.UnknownTrain("T-1082"),
					"for unknown train 'T-1082' (zA → doB1): neither approved nor queued"
				)
			)

		/** The result column of [resultsAndExpectedFragments], for the callback test. */
	}
}
