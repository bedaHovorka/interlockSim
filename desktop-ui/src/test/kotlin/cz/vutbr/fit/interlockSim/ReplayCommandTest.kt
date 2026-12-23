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
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandStreamRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayEventRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.RecordedCommandRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.ReplayHeaderRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.sim.Generator
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.emptyReplayOutcome
import cz.vutbr.fit.interlockSim.testutil.replayCommand
import cz.vutbr.fit.interlockSim.testutil.replayRunParameters
import cz.vutbr.fit.interlockSim.testutil.shuntingLoopAiRecording
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.testutil.writeReplayRunJson
import cz.vutbr.fit.interlockSim.testutil.writeReplayStreamJson
import cz.vutbr.fit.interlockSim.util.BuildIdentity
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.spyk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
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

	private fun recordingOf(outcome: ReplayOutcome): CommandStreamRecording =
		shuntingLoopAiRecording(END_TIME, outcome = outcome)

	private fun runJson(
		dir: Path,
		recording: CommandStreamRecording,
		example: String = ExampleNames.SHUNTING_LOOP_AI,
		endCause: RunEndCause = RunEndCause.NATURAL_COMPLETION
	): Path = writeReplayRunJson(dir, "replay-test", recording, example, endCause)

	/** A run JSON whose command stream is [stream], stored as it is. */
	private fun runJsonWithStream(
		dir: Path,
		stream: CommandStreamRecord
	): Path = writeReplayStreamJson(dir, "replay-test", stream)

	/** The run JSON form of a valid recording with one drained `approve_train`. */
	private fun validStream(): CommandStreamRecord =
		CommandStreamRecord.of(recordingOf(emptyReplayOutcome)).copy(
			commands =
				listOf(
					RecordedCommandRecord(
						seq = 0L,
						cycleId = 1L,
						observedAt = 0L,
						snapshotAt = 0L,
						drainedAt = 1L,
						author = "LLM",
						parentSeq = 0L,
						command = listOf("ApproveTrain", "T1"),
						lowLevel = listOf("AdmitTrain", "T1"),
						result = "Admitted"
					)
				)
		)

	private fun CommandStreamRecord.withCommand(change: (RecordedCommandRecord) -> RecordedCommandRecord) =
		copy(commands = commands.map(change))

	/** Fix round 1 (Copilot thread Asm31): every way a stored stream fails to convert is refused input, exit code 2. */
	private fun corruptStreams(): Map<String, CommandStreamRecord> {
		val valid = validStream()
		return mapOf(
			"an unknown command token" to valid.withCommand { it.copy(command = listOf("Teleport", "T1")) },
			"an unknown author" to valid.withCommand { it.copy(author = "ROBOT") },
			"a truncated token list" to valid.withCommand { it.copy(lowLevel = listOf("SetRoute", "T1", "zB")) },
			"a token left over" to valid.withCommand { it.copy(lowLevel = listOf("AdmitTrain", "T1", "T2")) },
			"an unknown event kind" to
				valid.copy(
					outcome =
						valid.outcome.copy(events = listOf(RailwayEventRecord(1.0, "TELEPORT", "T1", "", "")))
				),
			// Issue #1788: the recorded ticks no live run can stamp.
			"a drain tick before the first control step" to valid.withCommand { it.copy(drainedAt = 0L) },
			"a post tick two ticks before the drain" to
				valid.withCommand { it.copy(drainedAt = 3L, emergencyPostedTick = 1L) },
			"a post tick after the drain" to valid.withCommand { it.copy(emergencyPostedTick = 2L) }
		)
	}

	@Test
	fun `a command stream that does not convert is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val results =
			corruptStreams().map { (kind, stream) ->
				kind to replayCommand().run(runJsonWithStream(dir.resolve(kind.replace(' ', '-')), stream))
			}

		results.forEach { (kind, result) ->
			assertThat(result.exitCode, name = "exit code for $kind").isEqualTo(ReplayCommand.EXIT_REFUSED)
			assertThat(result.message, name = "message for $kind").startsWith("Replay refused: the command stream of")
			assertThat(result.message, name = "message for $kind").contains("is corrupt")
		}
	}

	/** Issue #1788: the drain window holds for a command of the main queue too, not for an emergency one only. */
	@Test
	fun `a recording with a routed command after the last control step is refused naming the command`(
		@TempDir dir: Path
	) {
		val stream = validStream().withCommand { it.copy(drainedAt = 500L) }

		val result = replayCommand().run(runJsonWithStream(dir, stream))

		assertThat(result.exitCode, name = result.message).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).startsWith("Replay refused: the recorded command 0 (AdmitTrain")
		assertThat(result.message).contains("after the last control step of the run")
		assertThat(result.verdict).isNull()
	}

	@Test
	fun `the valid stream of the corrupt cases converts`() {
		assertThat(validStream().toRecording().commands.size).isEqualTo(1)
	}

	@Test
	fun `a file that is not JSON is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val path = dir.resolve("broken.json").also { Files.writeString(it, "this is not JSON") }

		val result = replayCommand().run(path)

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).startsWith("Replay refused: cannot read the run JSON")
	}

	/** A run JSON of an example the registry has no replay target for is refused before any header check. */
	@Test
	fun `a run of an example that is not an LLM example is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val result = replayCommand().run(runJson(dir, recordingOf(emptyReplayOutcome), example = ExampleNames.SHUNTING_LOOP))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).isEqualTo("Replay refused: '${ExampleNames.SHUNTING_LOOP}' is not an LLM example")
		val registry = get<ExampleRegistry>()
		assertThat(
			registry.runningReplayHeaderOf(
				ExampleNames.SHUNTING_LOOP,
				0L,
				effectiveIdleBoundSimSeconds(get<DispatcherModelProfile>())
			)
		).isNull()
	}

	@Test
	fun `a recording made by another build is refused naming both builds`(
		@TempDir dir: Path
	) {
		val recording = recordingOf(emptyReplayOutcome)
		val other = recording.copy(header = recording.header.copy(build = "0.9+0000000"))

		val result = replayCommand().run(runJson(dir, other))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message)
			.contains("the recording's build is 0.9+0000000 but the running build has ${BuildIdentity.build}")
	}

	@Test
	fun `a recording made on another platform is refused naming both platforms`(
		@TempDir dir: Path
	) {
		val recording = recordingOf(emptyReplayOutcome)
		val other = recording.copy(header = recording.header.copy(platform = "native/linux/x64"))

		val result = replayCommand().run(runJson(dir, other))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message)
			.contains("the recording's platform is native/linux/x64 but the running build has ${BuildIdentity.platform}")
	}

	@Test
	fun `a recording stored without its build and platform is refused`(
		@TempDir dir: Path
	) {
		val stream = validStream()
		val result =
			replayCommand().run(runJsonWithStream(dir, stream.copy(header = stream.header.copy(build = null, platform = null))))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).contains("the recording's build is ${ReplayHeaderRecord.UNRECORDED}")
	}

	/**
	 * A parent the routed replay cannot feed (`hasRoutedForm`) is refused before any replay starts: a `reroute`, and
	 * an emergency `cancel_route` recorded without its emergency post tick.
	 */
	@Test
	fun `a recorded parent with no decision form is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val parents =
			mapOf(
				"reroute" to listOf("Reroute", "T1", "B", null),
				"emergency" to listOf("CancelRoute", "R1", "true")
			)

		parents.forEach { (kind, parent) ->
			val stream = validStream().withCommand { it.copy(command = parent) }

			val result = replayCommand().run(runJsonWithStream(dir.resolve(kind), stream))

			assertThat(result.exitCode, name = "exit code for $kind").isEqualTo(ReplayCommand.EXIT_REFUSED)
			assertThat(result.message, name = "message for $kind").contains("has no decision form")
		}
	}

	/**
	 * Issue #1588 review: the CLI gate is the routed feeder's own predicate, so a V2 `set_route` parent passes the read
	 * and reaches the replay. The batch names a snapshot the replay never keeps, so the replay stops at once with the
	 * missing-snapshot failure (exit 4) rather than the read's refusal (exit 2).
	 */
	@Test
	fun `a recorded V2 set_route parent passes the read and reaches the replay`(
		@TempDir dir: Path
	) {
		val stream =
			validStream().withCommand {
				it.copy(command = listOf("SetRoute", "T1", "B", null), observedAt = 0L, snapshotAt = 3L, drainedAt = 1L)
			}

		val result = replayCommand().run(runJsonWithStream(dir, stream))

		assertThat(result.message).doesNotContain("has no decision form")
		assertThat(result.exitCode, name = result.message).isEqualTo(ReplayCommand.EXIT_FAILED)
	}

	/**
	 * Fix round 3 (re-review N3): a replay whose run never delivers `RunEnded` has nothing to compare. The registry
	 * builds the real replay context, whose `run()` is stubbed out, so the capture and the feeder are published but
	 * no run end arrives; the replay is refused, never an uncaught exception.
	 */
	@Test
	fun `a replay that delivers no run end is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val registry = spyk(get<ExampleRegistry>())
		every { registry.replayContext(any(), any(), any()) } answers {
			spyk(callOriginal()).also { every { it.run() } just Runs }
		}

		val result =
			ReplayCommand(
				registry,
				get<SimulationContextFactory>(),
				get<DispatcherRunConfig>()
			).run(runJson(dir, recordingOf(emptyReplayOutcome)))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message)
			.isEqualTo("Replay refused: the replayed run delivered no run end; nothing was compared")
	}

	/**
	 * Issue #1576: a replay that cannot go on ([ReplayVerdict.Failed]) has its own exit code, 4, apart from a real
	 * difference (1). The recorded batch names a snapshot N after its drain D, which the replay never keeps at D: the
	 * same missing snapshot a replay whose tick schedule diverged from the recording meets.
	 */
	@Test
	fun `a replay that fails on a missing snapshot exits with code 4`(
		@TempDir dir: Path
	) {
		val stream = validStream().withCommand { it.copy(observedAt = 0L, snapshotAt = 3L, drainedAt = 1L) }

		val result = replayCommand().run(runJsonWithStream(dir, stream))

		assertThat(checkNotNull(result.verdict), name = result.message).isInstanceOf(ReplayVerdict.Failed::class)
		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_FAILED)
		assertThat(ReplayCommand.EXIT_FAILED).isEqualTo(4)
		assertThat(result.message).startsWith("Replay failed: cycle 1 needs snapshot N=3 at drain D=1")
	}

	/**
	 * Issue #1576 review: the replay arms its run harness the way [Main.armEngineWatchdog] arms `sim` and
	 * `example` - the run watchdog settings of the run config and the CLI exit action - so the guard can end
	 * the process when a cancelled kernel never returns. Pinned on a real harnessed context through
	 * [ReplayCommand.armReplayHarness]; [ReplayCommand.run] is the one-liner call site.
	 */
	@Test
	fun `the replay harness carries the exit action and the run watchdog of the config`() {
		val probe: (Int) -> Unit = { }
		val context =
			TestFixtures.loadShuntingXml().use { file ->
				get<SimulationContextFactory>().createContext(file) as DefaultSimulationContext
			}

		context.use {
			ReplayCommand(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				get<DispatcherRunConfig>(),
				probe
			).armReplayHarness(context)

			assertThat(context.runHarnessSettings.exitAction, name = "the installed CLI exit action")
				.isSameInstanceAs(probe)
			assertThat(context.runHarnessSettings.watchdog, name = "the run watchdog settings")
				.isEqualTo(get<DispatcherRunConfig>().watchdogSettings())
		}
	}

	/**
	 * Issue #1576: a replay the run watchdog's engine-liveness trigger ended exits with [ENGINE_STALLED_EXIT_CODE]
	 * (3), as every other run the trigger ends, and nothing is compared.
	 */
	@Test
	fun `a stalled replay exits with the engine stalled exit code 3`(
		@TempDir dir: Path
	) {
		val registry = spyk(get<ExampleRegistry>())
		every { registry.replayContext(any(), any(), any()) } answers {
			spyk(callOriginal()).also { every { it.run() } throws EngineStalledException(STALL_AT) }
		}

		val result =
			ReplayCommand(
				registry,
				get<SimulationContextFactory>(),
				get<DispatcherRunConfig>()
			).run(runJson(dir, recordingOf(emptyReplayOutcome)))

		assertThat(result.exitCode).isEqualTo(ENGINE_STALLED_EXIT_CODE)
		assertThat(ENGINE_STALLED_EXIT_CODE).isEqualTo(3)
		assertThat(result.verdict).isNull()
		assertThat(result.message).startsWith("Replay stalled: The run watchdog ended the run at t=$STALL_AT")
	}

	@Test
	fun `the replay exit codes are 0 equal, 1 different, 2 refused and 4 failed`() {
		assertThat(
			listOf(
				ReplayCommand.EXIT_EQUAL,
				ReplayCommand.EXIT_DIFFERENT,
				ReplayCommand.EXIT_REFUSED,
				ReplayCommand.EXIT_FAILED
			)
		).isEqualTo(listOf(0, 1, 2, 4))
	}

	@Test
	fun `a recording whose dispatcher mode left AUTO is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val result = replayCommand().run(runJsonWithStream(dir, validStream().copy(dispatcherModeAlwaysAuto = false)))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).startsWith("Replay refused: the dispatcher mode left AUTO during the run")
	}

	@Test
	fun `a recording that does not say its dispatcher mode is refused as unrecorded`(
		@TempDir dir: Path
	) {
		val result = replayCommand().run(runJsonWithStream(dir, validStream().copy(dispatcherModeAlwaysAuto = null)))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).contains("stayed AUTO (unrecorded)")
	}

	@Test
	fun `an all AUTO recording passes the dispatcher mode check`() {
		assertThat(ReplayCommand.dispatcherModeRefusal(recordingOf(emptyReplayOutcome))).isNull()
	}

	@Test
	fun `a difference of an unpinned build carries the caveat and a pinned one does not`() {
		val verdict = "Replay differs: First difference in events"

		assertThat(ReplayCommand.differentMessage(verdict, "development"))
			.isEqualTo("$verdict\n${ReplayHeader.UNPINNED_BUILD_CAVEAT}")
		assertThat(ReplayCommand.differentMessage(verdict, "1.0+unknown"))
			.isEqualTo("$verdict\n${ReplayHeader.UNPINNED_BUILD_CAVEAT}")
		assertThat(ReplayCommand.differentMessage(verdict, "1.0+54fcbc3e")).isEqualTo(verdict)
	}

	/**
	 * Fix round 1 (review finding I4): a replay runs to the requested end time, so a recording of a run stopped from
	 * outside before it is refused; every end cause the simulation decides itself in simulated time replays.
	 */
	@ParameterizedTest
	@EnumSource(RunEndCause::class)
	fun `each end cause is replayable or refused as pinned`(cause: RunEndCause) {
		val pinned =
			mapOf(
				RunEndCause.NATURAL_COMPLETION to true,
				RunEndCause.MANUAL_STOP to false,
				RunEndCause.TERMINATED_EARLY to true,
				RunEndCause.STARVED to true,
				RunEndCause.TIMEOUT_ABORT to false,
				RunEndCause.CRASH to false,
				RunEndCause.PROCESS_FAILED to true,
				RunEndCause.ENGINE_RETRY_BOUND to true,
				RunEndCause.ENGINE_STALLED to false,
				RunEndCause.DISPATCHER_IDLE to true,
				// Issue #1585: the failure bound counts failures of the off-simulation threads, at wall-clock times.
				RunEndCause.DISPATCHER_FAILURE_BOUND to false
			)
		val recording = recordingOf(ReplayOutcome(emptyList(), mapOf("endTime" to "42.0"), emptyList(), emptyMap()))

		val refusal = ReplayCommand.earlyEndRefusal(cause, recording)

		assertThat(pinned.keys, name = "every end cause is pinned").isEqualTo(RunEndCause.entries.toSet())
		assertThat(refusal == null, name = "$cause replayable").isEqualTo(checkNotNull(pinned[cause]))
		if (refusal != null) {
			assertThat(refusal).isEqualTo(
				"the run ended early ($cause) at t=42.0; replay is defined only for a run that reached its end time " +
					"or ended by the simulation's own rules"
			)
		}
	}

	@Test
	fun `a run JSON without an end cause is refused as ended early`() {
		assertThat(ReplayCommand.earlyEndRefusal(null, recordingOf(emptyReplayOutcome)))
			.isEqualTo(
				"the run ended early (no end cause recorded) at an unrecorded time; replay is defined only for a run " +
					"that reached its end time or ended by the simulation's own rules"
			)
	}

	@Test
	fun `a recording of a manually stopped run is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val result = replayCommand().run(runJson(dir, recordingOf(emptyReplayOutcome), endCause = RunEndCause.MANUAL_STOP))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).startsWith("Replay refused: the run ended early (MANUAL_STOP)")
	}

	@Test
	@Tag("integration-test")
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a replayed shuntingLoopAI stream replays byte-equal from its run JSON`(
		@TempDir dir: Path
	) {
		val first = replayCommand().run(runJson(dir.resolve("first"), recordingOf(emptyReplayOutcome)))
		val firstOutcome = (checkNotNull(first.verdict) as ReplayVerdict.Different).outcome

		val second = replayCommand().run(runJson(dir.resolve("second"), recordingOf(firstOutcome)))

		assertThat(checkNotNull(second.verdict), name = second.message).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat(second.exitCode).isEqualTo(ReplayCommand.EXIT_EQUAL)
		assertThat(first.exitCode).isEqualTo(ReplayCommand.EXIT_DIFFERENT)
		// The build tree is an unpinned build: the difference is caveated (fix round 2).
		assertThat(first.message).contains(ReplayHeader.UNPINNED_BUILD_CAVEAT)
	}

	@Test
	fun `a recording made with another DT_MAX is refused with the English message`(
		@TempDir dir: Path
	) {
		val recording = recordingOf(emptyReplayOutcome)
		val tampered = recording.copy(header = recording.header.copy(dtMax = Generator.DT_MAX * 2))

		val result = replayCommand().run(runJson(dir, tampered))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).contains("Replay refused: the recording's Generator.DT_MAX is 0.002")
	}

	@Test
	fun `a run JSON without a command stream is refused`(
		@TempDir dir: Path
	) {
		val path =
			DefaultRunSnapshotStore(dir).write(
				DefaultDispatcherRunRecorder(
					"no-stream",
					DispatcherArm.RULE_BASED,
					replayRunParameters
				).finish(RunEndCause.NATURAL_COMPLETION)
			)

		val result = replayCommand().run(path)

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).contains("holds no command stream")
		assertThat(Files.exists(path)).isEqualTo(true)
	}

	private companion object {
		const val END_TIME = 60.0
		const val STALL_AT = 5.0
	}
}
