/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1787): the shared fixtures of the `replay <run.json>` tests.
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.ReplayCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandStreamRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.effectiveIdleBoundSimSeconds
import org.koin.test.KoinTest
import org.koin.test.get
import java.nio.file.Path

/** The run parameters of every run JSON the replay tests write. */
internal val replayRunParameters =
	RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

/** A railway outcome with nothing in it, for a recording whose outcome no test compares. */
internal val emptyReplayOutcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())

/** The `replay` mode on the registry, context factory and run config of the running Koin. */
internal fun KoinTest.replayCommand(): ReplayCommand =
	ReplayCommand(get<ExampleRegistry>(), get<SimulationContextFactory>(), get<DispatcherRunConfig>())

/** The header the running build gives a `shuntingLoopAI` run of seed 0 with the declared model profile's idle bound. */
internal fun KoinTest.shuntingLoopAiReplayHeader(): ReplayHeader =
	checkNotNull(
		get<ExampleRegistry>().runningReplayHeaderOf(
			ExampleNames.SHUNTING_LOOP_AI,
			0L,
			effectiveIdleBoundSimSeconds(get<DispatcherModelProfile>())
		)
	)

/** A hand-built `shuntingLoopAI` recording of a run to [endTime], with no train. */
internal fun KoinTest.shuntingLoopAiRecording(
	endTime: Double,
	commands: List<RecordedCommand> = emptyList(),
	outcome: ReplayOutcome = emptyReplayOutcome,
	header: ReplayHeader = shuntingLoopAiReplayHeader()
): CommandStreamRecording =
	CommandStreamRecording(
		header = header,
		requestedEndTime = endTime,
		trains = emptyList(),
		commands = commands,
		outcome = outcome
	)

/** Writes the run JSON of a run [runId] that recorded [recording] to [dir]. */
internal fun writeReplayRunJson(
	dir: Path,
	runId: String,
	recording: CommandStreamRecording,
	example: String = ExampleNames.SHUNTING_LOOP_AI,
	endCause: RunEndCause = RunEndCause.NATURAL_COMPLETION
): Path {
	val recorder = DefaultDispatcherRunRecorder(runId, DispatcherArm.LLM_TOOL_CALLING, replayRunParameters)
	recorder.recordCommandStream(recording, undrainedCycles = 0L)
	return DefaultRunSnapshotStore(dir).write(recorder.finish(endCause).copy(example = example))
}

/** Writes to [dir] a `shuntingLoopAI` run JSON whose command stream is [stream], stored as it is. */
internal fun writeReplayStreamJson(
	dir: Path,
	runId: String,
	stream: CommandStreamRecord
): Path {
	val recorder = DefaultDispatcherRunRecorder(runId, DispatcherArm.LLM_TOOL_CALLING, replayRunParameters)
	val snapshot =
		recorder
			.finish(RunEndCause.NATURAL_COMPLETION)
			.copy(example = ExampleNames.SHUNTING_LOOP_AI, commandStream = stream)
	return DefaultRunSnapshotStore(dir).write(snapshot)
}
