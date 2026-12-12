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
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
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
 * ([IdleWorkWatchdog.boundFor] of the configured bound), so a recording made with another bound is refused with
 * exit code 2 instead of replaying "different". The dispatcher configuration of this class sets a non-default
 * bound ([BOUND]), as a `-Dinterlocksim.dispatcher.idleBoundSimSeconds` run would.
 */
@DisplayName("The replay header pins the effective idle bound (Issue #1575)")
class ReplayIdleBoundTest : KoinTestBase() {
	override fun getTestModule(): Module =
		module {
			// The override is included after testModuleFull, so its configuration wins.
			includes(
				testModuleFull,
				module { single<DispatcherRunConfig> { DispatcherRunConfig(idleBoundSimSeconds = BOUND) } }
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
			get<ExampleRegistry>().runningReplayHeaderOf(ExampleNames.SHUNTING_LOOP_AI, 0L, get<DispatcherRunConfig>())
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
	fun `a recording made with another idle bound is refused with exit code 2`(
		@TempDir dir: Path
	) {
		val other = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
		val recording = recordingOf(runningHeader().copy(idleBoundSimSeconds = other))

		val result = command().run(runJson(dir, recording))

		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message)
			.isEqualTo(
				"Replay refused: the recording's idleBoundSimSeconds is $other but the running build has $BOUND; " +
					"nothing was compared"
			)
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
	 * The `replay` mode of [Main] builds its [ReplayCommand] with the dispatcher configuration Koin holds, so the
	 * running header carries the configured bound ([BOUND]), not the default one: a recording made with the default
	 * bound is refused with exit code 2 and the message names [BOUND] as the running value.
	 */
	@Test
	fun `the replay mode of Main compares against the configured idle bound`(
		@TempDir dir: Path
	) {
		val other = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
		val path = runJson(dir, recordingOf(runningHeader().copy(idleBoundSimSeconds = other)))

		val exitCode = Main().runReplay(arrayOf("replay", path.toString()))

		assertThat(exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(command().run(path).message)
			.isEqualTo(
				"Replay refused: the recording's idleBoundSimSeconds is $other but the running build has $BOUND; " +
					"nothing was compared"
			)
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
