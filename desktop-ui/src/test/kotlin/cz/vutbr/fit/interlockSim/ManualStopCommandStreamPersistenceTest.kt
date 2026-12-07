/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482, fix round 1, Copilot thread Asm1y): a GUI manual stop persists the command stream after its run end.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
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
 * A manual stop of an LLM run reports STOPPED before the simulation thread delivers `RunEnded` (#1326). The
 * finalizer must not read the run's command stream then: it hands the write off to a background thread, which takes
 * the stream the simulation thread froze at the run end and persists it with the run. Here the context is not run;
 * the test plays the simulation thread and delivers the run end itself ([CommandStreamCapture.runEnded]).
 */
class ManualStopCommandStreamPersistenceTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun aiContext(root: Path): DefaultSimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI,
			"60"
		).also { it.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root)) }

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a manual stop before the run end persists the command stream once the run end arrives`(
		@TempDir root: Path
	) {
		val context = aiContext(root)
		val capture = checkNotNull(context.scope.publishedOrNull<CommandStreamCapture>())

		val persisted =
			DispatcherRunSummaries.finishAndPersist(
				context.scope,
				RunEndCause.MANUAL_STOP,
				runEndWait = DispatcherRunSummaries.RunEndWait(attempts = 600, intervalMillis = 100)
			)
		val pending = checkNotNull(persisted.pending)
		val doneBeforeRunEnd = pending.isDone
		val simulation = Thread(capture::runEnded, "simulation").apply { start() }
		simulation.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
		val written = pending.get(WAIT_SECONDS, TimeUnit.SECONDS)

		assertThat(persisted.file, name = "file written in the call").isNull()
		assertThat(doneBeforeRunEnd, name = "write done before the run end").isFalse()
		assertThat(written, name = "file written after the run end").isNotNull()
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.MANUAL_STOP)
		assertThat(snapshot.commandStream, name = "command stream").isNotNull()
		assertThat(snapshot.cyclesUndrained, name = "undrained cycles").isEqualTo(0L)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a manual stop whose run end never comes persists the run without a command stream`(
		@TempDir root: Path
	) {
		val context = aiContext(root)

		val persisted =
			DispatcherRunSummaries.finishAndPersist(
				context.scope,
				RunEndCause.MANUAL_STOP,
				runEndWait = DispatcherRunSummaries.RunEndWait(attempts = 1, intervalMillis = 1)
			)
		val written = checkNotNull(persisted.pending).get(WAIT_SECONDS, TimeUnit.SECONDS)

		assertThat(written, name = "file written").isNotNull()
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		assertThat(snapshot.commandStream, name = "command stream").isNull()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a stop after the run end persists the command stream in the call`(
		@TempDir root: Path
	) {
		val context = aiContext(root)
		checkNotNull(context.scope.publishedOrNull<CommandStreamCapture>()).runEnded()

		val persisted = DispatcherRunSummaries.finishAndPersist(context.scope, RunEndCause.MANUAL_STOP)

		assertThat(persisted.pending, name = "handed off").isNull()
		assertThat(persisted.file, name = "file written in the call").isNotNull()
		assertThat(DefaultRunSnapshotStore(root).readAll(root).single().commandStream).isNotNull()
	}

	private companion object {
		const val WAIT_SECONDS = 30L
	}
}
