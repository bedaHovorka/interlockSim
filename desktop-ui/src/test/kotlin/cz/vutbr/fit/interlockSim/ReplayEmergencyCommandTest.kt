/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1735): the `replay <run.json>` mode puts a recorded emergency command back.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The `replay` mode and a recorded emergency command (Issue #1735): the recorded `EmergencyCancel` goes back on the
 * replay arm's emergency queue at its recorded drain tick with its recorded post tick P, through the registry's own
 * wiring. A recording whose emergency command lies after the run's last control step is refused, naming it.
 *
 * The proof that a replay equals the ORIGINAL recording (stream, P and railway outcome) is
 * `RoutedEmergencyRecordReplayTest` in `:dispatcher-agent`, which records a real run with a live route; this class pins
 * the CLI's wiring and refusals, on a hand-built record whose route is not live on `shuntingLoopAI`.
 */
@DisplayName("The replay mode puts a recorded emergency command back (Issue #1735)")
class ReplayEmergencyCommandTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

	private fun command(): ReplayCommand =
		ReplayCommand(get<ExampleRegistry>(), get<SimulationContextFactory>(), get<DispatcherRunConfig>())

	private fun emergencyRecord(drainTick: Long) =
		RecordedCommand(
			seq = 0L,
			cycleId = 1L,
			observedTick = drainTick - 1,
			snapshotTick = drainTick - 1,
			drainTick = drainTick,
			author = ActionAuthor.LLM,
			parentSeq = 0L,
			parent = HighLevelCommand.CancelRoute("R1", emergency = true),
			command = LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L),
			result = "Refused",
			emergencyPostedTick = drainTick - 1
		)

	private fun recordingWith(record: RecordedCommand): CommandStreamRecording =
		CommandStreamRecording(
			header =
				checkNotNull(
					get<ExampleRegistry>().runningReplayHeaderOf(
						ExampleNames.SHUNTING_LOOP_AI,
						0L,
						effectiveIdleBoundSimSeconds(get<DispatcherModelProfile>())
					)
				),
			requestedEndTime = END_TIME,
			trains = emptyList(),
			commands = listOf(record),
			outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
		)

	private fun runJson(
		dir: Path,
		recording: CommandStreamRecording
	): Path {
		val recorder = DefaultDispatcherRunRecorder("replay-emergency-test", DispatcherArm.LLM_TOOL_CALLING, params)
		recorder.recordCommandStream(recording, undrainedCycles = 0L)
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION).copy(example = ExampleNames.SHUNTING_LOOP_AI)
		return DefaultRunSnapshotStore(dir).write(snapshot)
	}

	/** Replays [recording] on the registry's replay context and returns the command stream the replay recorded. */
	private fun replayedStream(recording: CommandStreamRecording): CommandStreamRecording =
		get<ExampleRegistry>().replayContext(get<SimulationContextFactory>(), ExampleNames.SHUNTING_LOOP_AI, recording).use {
			it.run()
			val capture = checkNotNull(it.scope.publishedOrNull<CommandStreamCapture>())
			capture.recording(it.getMetricsServices().getMetricsCollectionService().runRecord())
		}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `a recorded emergency cancel is put back at its drain tick and the replay records it`() {
		val recorded = recordingWith(emergencyRecord(drainTick = 3L))

		val replayed = replayedStream(recorded).commands

		assertThat(replayed, name = "replayed commands").hasSize(1)
		assertThat(replayed.single().command).isEqualTo(recorded.commands.single().command)
		assertThat(replayed.single().drainTick).isEqualTo(3L)
		assertThat(replayed.single().emergencyPostedTick, name = "the recorded P is kept, not re-stamped").isEqualTo(2L)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `a recording the replay itself recorded replays equal through the CLI`(
		@TempDir dir: Path
	) {
		val firstReplay = replayedStream(recordingWith(emergencyRecord(drainTick = 3L)))

		val result = command().run(runJson(dir, firstReplay))

		assertThat(result.message).startsWith("Replay byte-equal")
		assertThat(result.exitCode, name = result.message).isEqualTo(ReplayCommand.EXIT_EQUAL)
	}

	@Test
	fun `the last control step of the run still takes an emergency command and the next one does not`(
		@TempDir dir: Path
	) {
		val lastTick = (END_TIME / ReplayHeader.CONTROL_STEP_SIM_SECONDS).toLong() + 1L

		val accepted = command().run(runJson(dir.resolve("last"), recordingWith(emergencyRecord(drainTick = lastTick))))
		val refused = command().run(runJson(dir.resolve("late"), recordingWith(emergencyRecord(drainTick = lastTick + 1L))))

		assertThat(accepted.message).doesNotContain("cannot feed it")
		assertThat(refused.message).contains("cannot feed it")
	}

	@Test
	fun `a recording whose emergency command lies after the last control step is refused naming the command`(
		@TempDir dir: Path
	) {
		val result = command().run(runJson(dir, recordingWith(emergencyRecord(drainTick = LATE_TICK))))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).startsWith("Replay refused: the recorded emergency command 0")
		assertThat(result.message).contains("EmergencyCancel")
		assertThat(result.verdict).isEqualTo(null)
	}

	@Test
	fun `a recording whose emergency command was drained before the first control step is refused too`(
		@TempDir dir: Path
	) {
		val result = command().run(runJson(dir, recordingWith(emergencyRecord(drainTick = 0L))))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).startsWith("Replay refused: the recorded emergency command 0")
		assertThat(result.message).contains("before the first control step")
		assertThat(result.verdict).isEqualTo(null)
	}

	private companion object {
		const val END_TIME = 60.0

		/** Far past the last control step of a 60 s run at the 2 s control step. */
		const val LATE_TICK = 500L
	}
}
