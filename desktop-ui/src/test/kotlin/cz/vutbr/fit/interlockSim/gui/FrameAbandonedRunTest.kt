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
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.StallStartingMainProcess
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import kotlinx.coroutines.delay
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A user Stop of a hung run that the run watchdog then abandons (Issue #1990): the run JSON reads ENGINE_STALLED, so
 * the window must not say MANUAL_STOP.
 */
@DisplayName("Frame: Stop on a hung run that is abandoned (#1990)")
class FrameAbandonedRunTest : AbstractFrameTestBase() {
	@Test
	fun `the dashboard does not claim a manual stop for an abandoned run`(
		@TempDir root: Path
	) {
		val context =
			createExampleContextFromMap(
				get<ExampleRegistry>().examples,
				get<SimulationContextFactory>(),
				ExampleNames.MULTI_TRAIN_LOOP,
				END_TIME
			)
		context.scope.declare(DispatcherRunConfig(runId = "abandoned-stop", runsRoot = root.toString()))
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		val spin = FaultInjectionProcessFixture.spinAt(SPIN_AT)
		val spinningThread = AtomicReference<Thread>()
		val spinning = CountDownLatch(1)
		spin.onStall = {
			spinningThread.set(Thread.currentThread())
			spinning.countDown()
		}
		context.setMainProcess(StallStartingMainProcess(spin))
		val fakeNanos = AtomicLong(0L)
		// The fake clock runs only after the user stop, so the watchdog cannot abandon the run before it.
		val userStopped = AtomicBoolean(false)
		context.runHarnessSettings =
			RunHarnessSettings(
				clock = { fakeNanos.get() },
				ticker = {
					delay(1L)
					if (userStopped.get()) fakeNanos.addAndGet(STEP_NANOS)
				}
			)
		lateinit var frame: Frame
		runOnEDT {
			frame = Frame()
			frames.add(frame)
		}
		try {
			runOnEDT {
				frame.setContext(context)
				frame.startSimulation("abandoned-stop")
			}
			assertThat(spinning.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the run spins").isTrue()
			runOnEDT { frame.stopSimulation() }
			userStopped.set(true)
			frame.awaitRunStopped()
			awaitTrueWithin("the dashboard's last poll did not end", HANG_GUARD_MILLIS) {
				!frame.metricsDashboardPanel.hasOpenRun
			}

			var shown = ""
			runOnEDT { shown = frame.metricsDashboardPanel.textOf(MetricsDashboardPanel.END_CAUSE_NAME) }
			assertThat(shown, name = "end cause in the window").isEqualTo("End: –")
			val written = DefaultRunSnapshotStore(root).readAll(root).single()
			assertThat(written.endCause, name = "the persisted end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
		} finally {
			spin.release()
			spinningThread.get()?.join(TimeUnit.SECONDS.toMillis(HANG_GUARD_SECONDS))
			context.close()
		}
	}

	private companion object {
		const val END_TIME = "600"
		const val SPIN_AT = 5.0
		const val STEP_NANOS = 10_000_000_000L
	}
}
