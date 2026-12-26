/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1572, ruling R37 Q4): the run JSON counts a cycle refused whole at translation as refused.
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import org.junit.jupiter.api.Test

/**
 * A cycle whose every decision the translator refused has no drained command. The recorder takes the cycles with a
 * refusal at translation beside the recording, so such a cycle is in `cyclesRefused`, never in `cyclesUndrained`
 * (Issue #1572, ruling R37 Q4, D1).
 */
class TranslationRefusedCycleRecordingTest {
	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

	private val recording =
		CommandStreamRecording(
			header =
				ReplayHeader(
					RunRecordJsonWriter.SCHEMA_VERSION,
					"0.7.0",
					1L,
					0.1,
					"hash",
					1.0,
					2,
					"development",
					"jvm",
					IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
				),
			requestedEndTime = 60.0,
			trains = emptyList(),
			commands = emptyList(),
			outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
		)

	@Test
	fun `a cycle refused whole at translation is a refused cycle and not an undrained one`() {
		val recorder = DefaultDispatcherRunRecorder("n-refused", DispatcherArm.LLM_TOOL_CALLING, params)

		recorder.recordCommandStream(recording, undrainedCycles = 0L, refusedAtTranslation = setOf(4L))

		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)
		assertThat(snapshot.cyclesRefused, name = "refused cycles").isEqualTo(1L)
		assertThat(snapshot.cyclesUndrained, name = "undrained cycles").isEqualTo(0L)
	}
}
