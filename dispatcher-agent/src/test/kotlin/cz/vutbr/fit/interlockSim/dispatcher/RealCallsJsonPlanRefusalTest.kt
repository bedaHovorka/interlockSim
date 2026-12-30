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
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepAxes
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGrid
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGridCheck
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGridException
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * [PromptVariant.V2_REAL_CALLS] with [ToolMode.JSON_PLAN] (Issue #1804): the mode has no real tool calls, so every way
 * to the combination refuses it.
 */
class RealCallsJsonPlanRefusalTest {
	private val shipped = DispatcherModelProfiles.shipped

	@Test
	fun `a profile file with both does not load`() {
		val text = "p.tag=m:1\np.toolMode=JSON_PLAN\np.promptVariant=V2_REAL_CALLS\n"

		assertFailure {
			DispatcherModelProfiles.load(text.byteInputStream())
		}.messageContains("JSON_PLAN has no real tool calls")
	}

	@Test
	fun `a sweep grid cell with both is refused`() {
		val grid =
			SweepGrid(
				endTimeSeconds = 60,
				repeat = 1,
				perRunTimeoutSeconds = 30,
				axes =
					SweepAxes(
						profile = listOf(QWEN),
						promptVariant = listOf("V2_REAL_CALLS"),
						toolMode = listOf("JSON_PLAN")
					)
			)

		assertFailure { SweepGridCheck.check(grid, shipped) }
			.isInstanceOf<SweepGridException>()
			.messageContains("needs the prompt variant V2")
	}

	@Test
	fun `both -D flags warn and the run keeps tool calling`() {
		val flags =
			mapOf(
				DispatcherRunConfig.PROP_PROMPT_VARIANT to "V2_REAL_CALLS",
				DispatcherModelProfiles.PROP_TOOL_MODE to "JSON_PLAN"
			)
		val logger = LoggerFactory.getLogger("cz.vutbr.fit.interlockSim.dispatcher") as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		logger.addAppender(appender)
		val profile =
			try {
				shipped.resolve("qwen2.5:7b-instruct") { flags[it] }
			} finally {
				logger.detachAppender(appender)
			}

		assertThat(profile.promptVariant).isEqualTo(PromptVariant.V2_REAL_CALLS)
		assertThat(profile.toolMode).isEqualTo(ToolMode.INLINED_TOOL_CALLS)
		val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
		assertThat(warning.contains("JSON_PLAN has no real tool calls"), name = warning).isEqualTo(true)
	}

	private companion object {
		const val QWEN = "qwen25-7b-instruct"
	}
}
