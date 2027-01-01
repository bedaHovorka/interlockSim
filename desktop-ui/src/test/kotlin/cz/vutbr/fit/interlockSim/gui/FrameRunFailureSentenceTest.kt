/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.contains
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.StandstillDetails
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.test.get
import java.nio.file.Path
import javax.swing.SwingUtilities

/**
 * A real run that `errorStop` ends shows its sentence in the window (Issue #1957): the failure and its simulated time
 * come from the kernel through [Frame]. Needs a display, like every [AbstractFrameTestBase] class.
 */
@DisplayName("Frame: a failed run shows its sentence (#1957)")
class FrameRunFailureSentenceTest : AbstractFrameTestBase() {
	/** A main process that stops its run at [STOP_AT] the way a train does at a standstill. */
	private class StandstillMainProcess(
		private val context: DefaultSimulationContext
	) : LoopProcess() {
		private var stopped = false

		override suspend fun iteration() {
			if (stopped) return
			hold(STOP_AT)
			stopped = true
			context.errorStop(
				SimulationException(
					"Train #1: no route extension",
					StandstillDetails("Train #1", "S1", 180, atEntry = false)
				)
			)
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	fun `the window shows the train, the signal, the wait and the simulated time`(
		@TempDir root: Path
	) {
		val context =
			createExampleContextFromMap(
				get<ExampleRegistry>().examples,
				get<SimulationContextFactory>(),
				ExampleNames.MULTI_TRAIN_LOOP,
				END_TIME
			)
		context.scope.declare(DispatcherRunConfig(runId = "failure-sentence", runsRoot = root.toString()))
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		context.setMainProcess(StandstillMainProcess(context))
		lateinit var frame: Frame
		SwingUtilities.invokeAndWait {
			frame = Frame()
			frames.add(frame)
			frame.setContext(context)
			frame.startSimulation("failure-sentence")
		}
		frame.awaitRunStopped()

		var shown = ""
		SwingUtilities.invokeAndWait {
			shown = frame.metricsDashboardPanel.textOf(MetricsDashboardPanel.FAILURE_NAME)
		}
		assertThat(shown).contains(
			"Run stopped at 00:00:50.000: Train #1 waited 180 s at signal S1 and no route was set."
		)
	}

	private companion object {
		const val END_TIME = "600"
		const val STOP_AT = 50.0
	}
}
