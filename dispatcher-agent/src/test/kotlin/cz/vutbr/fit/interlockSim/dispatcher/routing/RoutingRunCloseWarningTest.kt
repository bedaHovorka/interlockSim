/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): a routing run that closes with work not drained says so, once.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isTrue
import assertk.assertions.single
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * `RoutingRun.close()` (Issue #1481, fix round 3): work posted before the close and never drained is abandoned
 * and logged in one WARN line; a run that closes with nothing left logs nothing.
 */
class RoutingRunCloseWarningTest {
	private val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private val appender = ListAppender<ILoggingEvent>()

	@BeforeEach
	fun attach() {
		appender.start()
		rootLogger.addAppender(appender)
	}

	@AfterEach
	fun detach() {
		rootLogger.detachAppender(appender)
	}

	private fun closeWarnings(): List<String> =
		appender.list
			.filter { it.level == Level.WARN && it.formattedMessage.startsWith("Routing run closed") }
			.map { it.formattedMessage }

	@Test
	fun `a run closed with a posted command and a refusal not drained logs one warning with both counts`() {
		val fixture = RoutedDrainFixture()
		val admit = LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L)
		fixture.post(admit to fixture.parent(HighLevelCommand.ApproveTrain("T1")))
		fixture.pipeline.ledger.refuse(
			fixture.parent(HighLevelCommand.ApproveTrain("T2")),
			Denial.Plain(DenialCode.DROPPED_INVALID, "refused at N"),
			cycleId = 1L
		)

		fixture.pipeline.close()

		assertThat(closeWarnings()).single().contains("1 posted command(s) and 1 refusal(s) not drained")
	}

	@Test
	fun `a run closed twice counts and warns once`() {
		val fixture = RoutedDrainFixture()
		val admit = LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L)
		fixture.post(admit to fixture.parent(HighLevelCommand.ApproveTrain("T1")))
		val run = fixture.pipeline.current

		// Replaced by the next start, then closed again by its own driver's bracket.
		run.close()
		run.close()

		assertThat(closeWarnings()).single().contains("1 posted command(s) and 0 refusal(s) not drained")
		assertThat(run.closed, name = "closed").isTrue()
	}

	@Test
	fun `a run closed with nothing left logs nothing`() {
		RoutedDrainFixture().pipeline.close()

		assertThat(closeWarnings()).isEmpty()
	}
}
