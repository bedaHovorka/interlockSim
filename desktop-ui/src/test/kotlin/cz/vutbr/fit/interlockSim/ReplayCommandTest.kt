/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): the `replay <run.json>` mode.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.sim.Generator
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The `replay <run.json>` mode of Issue #1482 ([ReplayCommand]) on `shuntingLoopAI`: the run JSON's command stream
 * is replayed through the LLM arm's own wiring with no dispatcher thread and no routing thread. Without a live
 * model no LLM run can be recorded here (the recorded `shuntingLoopAI` run is the manual step of the issue), so the
 * end-to-end case replays a stream with no command, takes the outcome that replay gave as the recording, and
 * replays that: the second replay must be byte-equal, which pins the mode's wiring as deterministic. A header
 * mismatch and a run JSON without a stream are refused with exit code 2.
 */
@DisplayName("The replay mode replays the command stream of a run JSON (Issue #1482)")
class ReplayCommandTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

	private fun command(): ReplayCommand = ReplayCommand(get<ExampleRegistry>(), get<SimulationContextFactory>())

	private fun recordingOf(outcome: ReplayOutcome): CommandStreamRecording =
		CommandStreamRecording(
			header = checkNotNull(get<ExampleRegistry>().runningReplayHeaderOf(ExampleNames.SHUNTING_LOOP_AI, 0L)),
			requestedEndTime = END_TIME,
			trains = emptyList(),
			commands = emptyList(),
			outcome = outcome
		)

	private fun runJson(
		dir: Path,
		recording: CommandStreamRecording,
		example: String = ExampleNames.SHUNTING_LOOP_AI
	): Path {
		val recorder = DefaultDispatcherRunRecorder("replay-test", DispatcherArm.LLM_TOOL_CALLING, params)
		recorder.recordCommandStream(recording, undrainedCycles = 0L)
		val snapshot: DispatcherRunSnapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION).copy(example = example)
		return DefaultRunSnapshotStore(dir).write(snapshot)
	}

	@Test
	@Tag("integration-test")
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a replayed shuntingLoopAI stream replays byte-equal from its run JSON`(
		@TempDir dir: Path
	) {
		val empty = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
		val first = command().run(runJson(dir.resolve("first"), recordingOf(empty)))
		val firstOutcome = (checkNotNull(first.verdict) as ReplayVerdict.Different).outcome

		val second = command().run(runJson(dir.resolve("second"), recordingOf(firstOutcome)))

		assertThat(checkNotNull(second.verdict), name = second.message).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat(second.exitCode).isEqualTo(ReplayCommand.EXIT_EQUAL)
		assertThat(first.exitCode).isEqualTo(ReplayCommand.EXIT_DIFFERENT)
	}

	@Test
	fun `a recording made with another DT_MAX is refused with the English message`(
		@TempDir dir: Path
	) {
		val recording = recordingOf(ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap()))
		val tampered = recording.copy(header = recording.header.copy(dtMax = Generator.DT_MAX * 2))

		val result = command().run(runJson(dir, tampered))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).contains("Replay refused: the recording's Generator.DT_MAX is 0.002")
	}

	@Test
	fun `a run JSON without a command stream is refused`(
		@TempDir dir: Path
	) {
		val path =
			DefaultRunSnapshotStore(dir).write(
				DefaultDispatcherRunRecorder("no-stream", DispatcherArm.RULE_BASED, params).finish(RunEndCause.NATURAL_COMPLETION)
			)

		val result = command().run(path)

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).contains("holds no command stream")
		assertThat(Files.exists(path)).isEqualTo(true)
	}

	private companion object {
		const val END_TIME = 60.0
	}
}
