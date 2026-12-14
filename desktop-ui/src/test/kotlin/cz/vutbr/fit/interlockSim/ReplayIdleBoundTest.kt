/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1575): the replay header pins the effective idle bound.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotInstanceOf
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandStreamRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Issue #1575: the replay header records the effective idle bound of the run watchdog's idle-work trigger
 * ([IdleWorkWatchdog.boundFor] of the configured bound). Since Issue #1587 a live LLM run takes the bound from its
 * declared model profile, and a replay takes the bound its recording carries, never a profile's: a recording made
 * with another bound replays with it, and only a recording without a bound is refused with exit code 2. The model
 * profile and the dispatcher configuration of this class set a non-default bound ([BOUND]), as a
 * `-Dinterlocksim.dispatcher.idleBoundSimSeconds` run would.
 */
@DisplayName("The replay header pins the effective idle bound (Issue #1575, #1587)")
class ReplayIdleBoundTest : KoinTestBase() {
	override fun getTestModule(): Module =
		module {
			// The override is included after testModuleFull, so its configuration wins.
			includes(
				testModuleFull,
				module {
					single<DispatcherRunConfig> { DispatcherRunConfig(idleBoundSimSeconds = BOUND) }
					single<DispatcherModelProfile> {
						checkNotNull(DispatcherModelProfiles.shipped.byTag("qwen2.5:7b-instruct")).copy(idleBoundSimSeconds = BOUND)
					}
				}
			)
		}

	private val params =
		RunParameters(
			tickPeriodMs = 0L,
			historyN = 0,
			temperature = 0.0,
			maxActionsPerTick = 3,
			model = "",
			seed = null
		)

	private val emptyOutcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())

	private fun command(): ReplayCommand =
		ReplayCommand(get<ExampleRegistry>(), get<SimulationContextFactory>(), get<DispatcherRunConfig>())

	private fun runningHeader(): ReplayHeader =
		checkNotNull(
			get<ExampleRegistry>().runningReplayHeaderOf(
				ExampleNames.SHUNTING_LOOP_AI,
				0L,
				effectiveIdleBoundSimSeconds(get<DispatcherModelProfile>())
			)
		)

	private fun recordingOf(header: ReplayHeader): CommandStreamRecording =
		CommandStreamRecording(
			header = header,
			requestedEndTime = END_TIME,
			trains = emptyList(),
			commands = emptyList(),
			outcome = emptyOutcome
		)

	private fun runJson(
		dir: Path,
		recording: CommandStreamRecording
	): Path {
		val recorder = DefaultDispatcherRunRecorder("idle-bound-test", DispatcherArm.LLM_TOOL_CALLING, params)
		recorder.recordCommandStream(recording, undrainedCycles = 0L)
		return DefaultRunSnapshotStore(dir).write(
			recorder.finish(RunEndCause.NATURAL_COMPLETION).copy(example = ExampleNames.SHUNTING_LOOP_AI)
		)
	}

	@Test
	fun `the running header carries the effective idle bound`() {
		assertThat(runningHeader().idleBoundSimSeconds)
			.isEqualTo(IdleWorkWatchdog.boundFor(BOUND, longestPlannedDwellSeconds = 0.0))
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `an LLM example records the effective idle bound in its stream header`() {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopAIExample",
				ExampleNames.SHUNTING_LOOP_AI
			)

		val capture = checkNotNull(context.scope.publishedOrNull<CommandStreamCapture>()) { "no command stream capture" }
		val step = (context.mainProcess as? ShuntingLoop)?.controlStepListener
		assertThat(checkNotNull(step), name = "the shuntingLoopAI idle-work step").isInstanceOf(IdleWorkWatchdogStep::class)
		assertThat(
			(checkNotNull(step) as IdleWorkWatchdogStep).watchdog.boundSimSeconds,
			name = "the armed idle-work bound is the recorded one"
		).isEqualTo(capture.header.idleBoundSimSeconds)

		assertThat(capture.header.idleBoundSimSeconds).isEqualTo(BOUND)
	}

	@Test
	fun `the idle bound round-trips through the run JSON`(
		@TempDir dir: Path
	) {
		val recording = recordingOf(runningHeader())

		val read = DefaultRunSnapshotStore.decode(Files.readString(runJson(dir, recording)))

		assertThat(checkNotNull(read.commandStream).header.idleBoundSimSeconds).isEqualTo(BOUND)
		assertThat(checkNotNull(read.commandStream).toRecording().header).isEqualTo(recording.header)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a replay of a recording made with another idle bound is armed with the recorded bound`() {
		val other = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
		val recording = recordingOf(runningHeader().copy(idleBoundSimSeconds = other))

		val context =
			get<ExampleRegistry>().replayContext(get<SimulationContextFactory>(), ExampleNames.SHUNTING_LOOP_AI, recording)

		context.use {
			val step = ((it as DefaultSimulationContext).mainProcess as? ShuntingLoop)?.controlStepListener
			assertThat((checkNotNull(step) as IdleWorkWatchdogStep).watchdog.boundSimSeconds, name = "armed bound")
				.isEqualTo(other)
		}
	}

	@Test
	fun `a recording stored without an idle bound is refused as unrecorded`(
		@TempDir dir: Path
	) {
		val stream = CommandStreamRecord.of(recordingOf(runningHeader()))
		val unrecorded = stream.copy(header = stream.header.copy(idleBoundSimSeconds = null))
		val snapshot =
			DefaultDispatcherRunRecorder("idle-bound-test", DispatcherArm.LLM_TOOL_CALLING, params)
				.finish(RunEndCause.NATURAL_COMPLETION)
				.copy(example = ExampleNames.SHUNTING_LOOP_AI, commandStream = unrecorded)
		val path = DefaultRunSnapshotStore(dir).write(snapshot)

		val result = command().run(path)

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message)
			.isEqualTo(
				"Replay refused: the recording's idleBoundSimSeconds is ${ReplayHeader.UNRECORDED} but the running " +
					"build has $BOUND; nothing was compared"
			)
	}

	/**
	 * Fix round 2 of #1587 (Copilot thread EL): the running header is built from the recorded bound, so a stored one
	 * that is not a usable idle bound is refused before the header comparison is reached — no run could have recorded
	 * it, and replaying a `[+temperature]`-style corrupt stream would arm the replayed run's watchdog with it.
	 */
	@Test
	fun `a recording whose stored idle bound is not positive and finite is refused before the header comparison`(
		@TempDir dir: Path
	) {
		val stream = CommandStreamRecord.of(recordingOf(runningHeader()))
		val corrupt = stream.copy(header = stream.header.copy(idleBoundSimSeconds = 0.0))
		val snapshot =
			DefaultDispatcherRunRecorder("idle-bound-test", DispatcherArm.LLM_TOOL_CALLING, params)
				.finish(RunEndCause.NATURAL_COMPLETION)
				.copy(example = ExampleNames.SHUNTING_LOOP_AI, commandStream = corrupt)
		val path = DefaultRunSnapshotStore(dir).write(snapshot)

		val result = command().run(path)

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message)
			.isEqualTo(
				"Replay refused: the recording's idleBoundSimSeconds is 0.0 but the running build has " +
					"a positive finite idle bound; nothing was compared"
			)
		assertThat(
			(checkNotNull(result.verdict) as ReplayVerdict.Refused).mismatch.field,
			name = "the refused field is the idle bound"
		).isEqualTo(ReplayHeader.FIELD_IDLE_BOUND)
	}

	/**
	 * The `replay` mode of [Main] takes the recorded bound (Issue #1587): a recording made with the default bound is
	 * not refused on its header although the configured bound is [BOUND].
	 */
	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the replay mode of Main replays a recording made with another idle bound`(
		@TempDir dir: Path
	) {
		val other = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
		val path = runJson(dir, recordingOf(runningHeader().copy(idleBoundSimSeconds = other)))

		val exitCode = Main().runReplay(arrayOf("replay", path.toString()))

		assertThat(exitCode).isNotEqualTo(ReplayCommand.EXIT_REFUSED)
		// Ruling F3 of #1587: no header refusal on the idle bound (a -D or profile bound is ignored on replay).
		val verdict = command().run(path).verdict
		assertThat(
			(verdict as? ReplayVerdict.Refused)?.mismatch?.field,
			name = "refused field"
		).isNotEqualTo(ReplayHeader.FIELD_IDLE_BOUND)
		assertThat(checkNotNull(verdict), name = "verdict").isNotInstanceOf(ReplayVerdict.Refused::class)
	}

	@Test
	fun `the replay mode of Main refuses a call without a run JSON path`() {
		assertThat(Main().runReplay(arrayOf("replay"))).isEqualTo(ReplayCommand.EXIT_REFUSED)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a recording made with the running idle bound replays`(
		@TempDir dir: Path
	) {
		val result = command().run(runJson(dir, recordingOf(runningHeader())))

		assertThat(result.exitCode, name = result.message).isNotEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(checkNotNull(result.verdict)).isInstanceOf(ReplayVerdict.Different::class)
	}

	private companion object {
		/** A non-default configured idle bound, in simulated seconds. */
		const val BOUND = 450.0

		const val END_TIME = 60.0
	}
}
