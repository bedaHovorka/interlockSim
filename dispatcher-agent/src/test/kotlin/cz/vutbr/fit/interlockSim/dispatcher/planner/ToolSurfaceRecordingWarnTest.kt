/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.single
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * The recorded tool surface of an LLM run whose prompt variant names no `PromptVariant` (Issue #1588 review): the run
 * JSON still records the default V1 surface, and the recorder says so in a WARN instead of recording it silently. An
 * untracked variant (the `unspecified` default) and a V2 variant give no WARN.
 */
class ToolSurfaceRecordingWarnTest {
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

	private fun surfaceWarnings(): List<String> =
		appender.list
			.filter { it.level == Level.WARN && it.formattedMessage.contains("names no PromptVariant") }
			.map { it.formattedMessage }

	private fun finish(variant: String): DispatcherRunSnapshot =
		DefaultDispatcherRunRecorder(
			runId = "run-$variant",
			arm = DispatcherArm.LLM_TOOL_CALLING,
			params =
				RunParameters(
					tickPeriodMs = 0L,
					historyN = 0,
					temperature = 0.0,
					maxActionsPerTick = 3,
					model = "m",
					seed = null,
					promptVariant = variant
				)
		).finish(RunEndCause.NATURAL_COMPLETION)

	@Test
	fun `an unparseable prompt variant records the default surface with a WARN`() {
		val snapshot = finish("V9")

		assertThat(snapshot.toolSurface).isEqualTo(ToolSurface.DEFAULT.name)
		assertThat(snapshot.toolNames).isEqualTo(ToolSurface.DEFAULT.toolNames)
		assertThat(surfaceWarnings()).single().contains("'V9'")
	}

	@Test
	fun `an untracked or a V2 prompt variant gives no WARN`() {
		assertThat(finish(RunParameters.DEFAULT_PROMPT_VARIANT).toolSurface).isEqualTo(ToolSurface.DEFAULT.name)
		assertThat(finish("V2").toolSurface).isEqualTo(ToolSurface.V2.name)
		assertThat(surfaceWarnings()).isEmpty()
	}
}
