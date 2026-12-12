/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482, fix round 2, re-review N5): a run whose dispatcher mode left AUTO is recorded so and not replayed.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The LLM arm's capture samples the context's own [DispatcherModeState] (the one the applier gates on and the GUI
 * switches). The context is not run: the test plays the simulation thread, samples once as a control step does and
 * delivers the run end ([CommandStreamCapture.runEnded]); the run JSON is then replayed by [ReplayCommand].
 */
class DispatcherModeRecordingTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun aiContext(root: Path): DefaultSimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI,
			"60"
		).also { it.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root)) }

	/** Records one control step in [mode] and the run end, and persists the run; returns its run JSON. */
	private fun recordedIn(
		root: Path,
		mode: DispatcherMode
	): Path {
		val context = aiContext(root)
		checkNotNull(context.scope.getOrNull<DispatcherModeState>()).setOverride(mode)
		val capture = checkNotNull(context.scope.publishedOrNull<CommandStreamCapture>())
		capture.noteDispatcherMode()
		capture.runEnded()
		val persisted =
			DispatcherRunSummaries.finishAndPersist(
				context.scope,
				RunEndCause.NATURAL_COMPLETION,
				example = ExampleNames.SHUNTING_LOOP_AI
			)
		return checkNotNull(persisted.file)
	}

	private fun command(): ReplayCommand =
		ReplayCommand(get<ExampleRegistry>(), get<SimulationContextFactory>(), get<DispatcherRunConfig>())

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a run switched to MANUAL is recorded as not AUTO and refused at replay`(
		@TempDir root: Path
	) {
		val json = recordedIn(root, DispatcherMode.MANUAL)

		val stream = checkNotNull(DefaultRunSnapshotStore(root).readAll(root).single().commandStream)
		val result = command().run(json)

		assertThat(stream.dispatcherModeAlwaysAuto, name = "recorded AUTO").isEqualTo(false)
		assertThat(result.exitCode).isEqualTo(ReplayCommand.EXIT_REFUSED)
		assertThat(result.message).startsWith("Replay refused: the dispatcher mode left AUTO during the run")
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a run in SEMI_AUTO is recorded as not AUTO`(
		@TempDir root: Path
	) {
		recordedIn(root, DispatcherMode.SEMI_AUTO)

		val stream = checkNotNull(DefaultRunSnapshotStore(root).readAll(root).single().commandStream)

		assertThat(stream.dispatcherModeAlwaysAuto, name = "recorded AUTO").isEqualTo(false)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `an all AUTO run is recorded as AUTO and passes the mode check`(
		@TempDir root: Path
	) {
		recordedIn(root, DispatcherMode.AUTO)

		val stream = checkNotNull(DefaultRunSnapshotStore(root).readAll(root).single().commandStream)

		assertThat(stream.dispatcherModeAlwaysAuto, name = "recorded AUTO").isEqualTo(true)
		assertThat(ReplayCommand.dispatcherModeRefusal(stream.toRecording())).isNull()
	}
}
