/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Integration test: Frame logs a final dispatcher metrics summary on simulation stop
	Tests require a non-headless display — skipped automatically in CI.
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsCollectionService
import cz.vutbr.fit.interlockSim.testutil.FakeMetricsCollectionService
import cz.vutbr.fit.interlockSim.testutil.createMockShuntingContext
import cz.vutbr.fit.interlockSim.testutil.withStartedSimulation
import io.mockk.confirmVerified
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * Verifies that [Frame]'s `SimulationController.SimulationStatus.STOPPED` handler logs a
 * final dispatcher metrics summary when a [MeasuringPlanAdapter] is registered in the
 * active [cz.vutbr.fit.interlockSim.context.SimulationContext]'s Koin scope (the
 * shuntingLoopAI example wiring — see ExampleRegistry.createShuntingLoopAIGuiExample), and
 * that it does nothing for contexts without one (every other example).
 *
 * Also verifies (SP2c.22, Issue #845) that [Frame] calls
 * [DispatcherRunRecorder.finish] and [DispatcherRunRecorder.logFinalSummary] on STOPPED
 * when a [DispatcherRunRecorder] is present in scope — with the correct
 * [cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause] for both the manual-stop path
 * ([Frame.stopSimulation]) and the natural-completion path (the monitor thread in
 * [SimulationController]'s `launchMonitorThread` detecting the run finished on its own).
 *
 * [SimulationController.lastRunEnd] (Issue #1586; first `lastStopWasNatural`, #845) is what makes the two
 * paths distinguishable at the `Frame` level; before that property existed, `Frame`'s `onStateChanged` STOPPED
 * handler could not tell the two paths apart and always finished the run with
 * `RunEndCause.MANUAL_STOP`, even for a naturally-completed run — see that property's kdoc
 * for the race-free read protocol.
 *
 * Extends [AbstractFrameTestBase]:
 * - Tagged as `@Tag("integration-test")` — run via `./gradlew integrationTest`
 * - Skipped automatically in headless CI environments (no X11 display)
 *
 * @see FrameSimulationLifecycleTest for the broader Frame simulation lifecycle test suite
 * @see SimulationControllerTest.onCompletedInvokedOnNaturalFinish for the underlying
 *   [SimulationController]-level proof that natural completion reaches
 *   `onStateChanged(SimulationStatus.STOPPED)`
 */
@DisplayName("Frame dispatcher final metrics log")
class FrameDispatcherMetricsLogTest : AbstractFrameTestBase() {
	private lateinit var frame: Frame

	@BeforeEach
	override fun setUp() {
		super.setUp() // checks for headless; skips test if no display
		SwingUtilities.invokeAndWait {
			frame = Frame()
			frames.add(frame) // registered for auto-disposal in tearDown()
		}
	}

	@AfterEach
	override fun tearDown() {
		if (this::frame.isInitialized) {
			frame.stopSimulationAndAwaitStopped()
		}
		super.tearDown()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("logFinalSummary is called when a MeasuringPlanAdapter is in scope and the simulation stops")
	fun logsFinalSummaryWhenAdapterPresent() {
		val context = createMockShuntingContext()

		val measuringAdapter = mockk<MeasuringPlanAdapter>(relaxed = true)
		context.scope.publish(measuringAdapter)

		frame.withStartedSimulation(context) {
			frame.stopSimulationAndAwaitStopped()

			// #1096 review: release now runs on a background thread (after persistence — see
			// releaseHappensAfterPersistenceOnStop) — poll before the synchronous verifies below.
			verify(timeout = 5000, exactly = 1) { measuringAdapter.releaseAgent() }
			verify(exactly = 1) { measuringAdapter.logFinalSummary() }
			confirmVerified(measuringAdapter)
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("stopping a simulation without a MeasuringPlanAdapter in scope does not throw")
	fun noThrowWhenAdapterAbsent() {
		val context = createMockShuntingContext()

		frame.withStartedSimulation(context) {
			// Must not throw even though context.scope has no MeasuringPlanAdapter registered.
		}
	}

	// ── SP2c.22 (#845) — DispatcherRunRecorder integration ───────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName(
		"SP2c.22: finish and logFinalSummary called on DispatcherRunRecorder when simulation stops (MANUAL_STOP path)"
	)
	fun runRecorderFinishAndLogCalledOnStop() {
		val context = createMockShuntingContext()

		val runRecorder = mockk<DispatcherRunRecorder>(relaxed = true)
		context.scope.declare(runRecorder)

		frame.withStartedSimulation(context) {
			frame.stopSimulationAndAwaitStopped()

			// Issue #834 (SP2c.11): DispatcherRunSummaries.finishAndPersist also records the run's
			// RailwayOutcome before finish()/logFinalSummary() — see that method's kdoc.
			verify(exactly = 1) { runRecorder.recordRailwayOutcome(any()) }
			// Issue #1476: the counted automatics without an action path, added once before finish().
			verify(exactly = 1) { runRecorder.onCountedAutomatics(any()) }
			verify(exactly = 1) { runRecorder.finish(any()) }
			verify(exactly = 1) { runRecorder.logFinalSummary(wiredDispatcher = false) }
			confirmVerified(runRecorder)
		}
	}

	/**
	 * Issue #930 changed what this path records. `MockSimulationContext.run()` returns immediately
	 * without moving a train, so the railway genuinely achieved nothing, and
	 * `DispatcherRunSummaries.starvationAdjusted` records the natural completion as
	 * [RunEndCause.STARVED]. That is the fix working: before it, this same dead run was written as
	 * `completedNaturally = true` and counted by the A4 gate as a pass.
	 *
	 * The natural-versus-manual distinction this test was originally written for (SP2c.22) is still
	 * pinned, by [runRecorderFinishCalledWithNaturalCompletionCauseOnHealthyRailway] on the healthy
	 * side and by the manual-stop test above on the other.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName(
		"SP2c.22 + #930: finish called with RunEndCause.STARVED when a simulation that moved " +
			"nothing finishes on its own"
	)
	fun runRecorderFinishCalledWithStarvedCauseOnDeadRailway() {
		val started = CountDownLatch(1)
		// MockSimulationContext.run() returns immediately (it does not run a real kDisco
		// loop), so SimulationController's monitor thread observes the runner has already
		// finished within one poll interval and drives the natural-completion STOPPED path
		// on its own — frame.stopSimulation() is deliberately never called here.
		val context = createMockShuntingContext()
		context.addPropertyChangeListener { _ -> started.countDown() }

		val runRecorder = mockk<DispatcherRunRecorder>(relaxed = true)
		context.scope.declare(runRecorder)

		frame.withStartedSimulation(context) {
			verify(timeout = 5000) { runRecorder.finish(RunEndCause.STARVED) }
			verify(timeout = 5000) { runRecorder.logFinalSummary(wiredDispatcher = false) }
			SwingUtilities.invokeAndWait {
				assertThat(frame.statusBar.isStarvedIndicatorVisible()).isTrue()
				assertThat(frame.statusBar.starvedIndicatorText()).isEqualTo(StatusBar.STARVED_BADGE_TEXT)
			}
		}
	}

	/**
	 * The healthy counterpart: when the railway did achieve something, the GUI must still record a
	 * plain [RunEndCause.NATURAL_COMPLETION] and must not raise the starvation badge. Without this,
	 * #930's adjustment could degenerate into "every GUI run is starved" and nothing would catch it.
	 *
	 * The railway figures come from the scoped `MetricsCollectionService`, so declaring a stand-in
	 * that reports one completed journey is enough — no real simulation is needed.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("#930: finish called with RunEndCause.NATURAL_COMPLETION when the railway made progress")
	fun runRecorderFinishCalledWithNaturalCompletionCauseOnHealthyRailway() {
		val context = createMockShuntingContext()

		val runRecorder = mockk<DispatcherRunRecorder>(relaxed = true)
		context.scope.declare(runRecorder)
		context.scope.declare<MetricsCollectionService>(FakeMetricsCollectionService(completedTrains = 1))

		frame.withStartedSimulation(context) {
			verify(timeout = 5000) { runRecorder.finish(RunEndCause.NATURAL_COMPLETION) }
			SwingUtilities.invokeAndWait {
				assertThat(frame.statusBar.isStarvedIndicatorVisible()).isFalse()
			}
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("SP2c.22: stopping without a DispatcherRunRecorder in scope does not throw")
	fun noThrowWhenRunRecorderAbsent() {
		val context = createMockShuntingContext()

		frame.withStartedSimulation(context) {
			// Must not throw even though context.scope has no DispatcherRunRecorder registered.
		}
	}

	// ── Issue #1072 — end-of-run animation + agent release ─────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("#1072: STOPPED pauses the AnimationController (manual stop)")
	fun animationPausedOnManualStop() {
		val context = createMockShuntingContext()
		val running = context.holdRunUntilInterrupted()
		try {
			SwingUtilities.invokeAndWait {
				frame.setContext(context)
				frame.startSimulation()
			}
			assertThat(running.await(5, TimeUnit.SECONDS)).isTrue()

			SwingUtilities.invokeAndWait {
				assertThat(frame.railwayNetGridCanvas.animationController!!.isActive).isTrue()
			}
			// Issue #1586: the STOPPED handler runs once the run ended, after stopSimulation() returned.
			frame.stopSimulationAndAwaitStopped()
			SwingUtilities.invokeAndWait {
				assertThat(frame.railwayNetGridCanvas.animationController!!.isActive).isFalse()
				// #1096 review: STOPPED must capture the final frame before pausing (Task 5's
				// captureFinalFrameAndPause), not just pause. captureFinalFrameAndPause captures
				// BEFORE stop() clears the semaphore/switch caches; a capture running after stop
				// (the old pauseAnimation-only ordering) would produce empty signal states.
				assertThat(
					frame.railwayNetGridCanvas.animationController!!
						.currentState.signalStates
				).isNotEmpty()
			}
		} finally {
			frame.stopSimulationAndAwaitStopped()
			context.close()
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("#1096 review: the Koog agent is released after persistence, not before (STOPPED path)")
	fun releaseHappensAfterPersistenceOnStop() {
		val context = createMockShuntingContext()
		val measuringAdapter = mockk<MeasuringPlanAdapter>(relaxed = true)
		val runRecorder = mockk<DispatcherRunRecorder>(relaxed = true)
		context.scope.publish(measuringAdapter)
		context.scope.declare(runRecorder)

		frame.withStartedSimulation(context) {
			frame.stopSimulationAndAwaitStopped()

			// Release now runs on a background thread — poll for it before asserting order.
			verify(timeout = 5000) { runRecorder.finish(any()) }
			verify(timeout = 5000) { measuringAdapter.releaseAgent() }
			// Pre-fix code released the agent (line 297) BEFORE finishAndPersist (line 317) —
			// a throwing release would have lost the run JSON and the STARVED verdict (#930).
			verifyOrder {
				runRecorder.finish(any())
				measuringAdapter.releaseAgent()
			}
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("#1072: natural completion pauses the AnimationController and releases the Koog agent")
	fun animationPausedAndAgentReleasedOnNaturalCompletion() {
		val context = createMockShuntingContext()
		val measuringAdapter = mockk<MeasuringPlanAdapter>(relaxed = true)
		context.scope.publish(measuringAdapter)

		frame.withStartedSimulation(context) {
			verify(timeout = 5000) { measuringAdapter.releaseAgent() }
			verify(timeout = 5000) { measuringAdapter.logFinalSummary() }
			SwingUtilities.invokeAndWait {
				assertThat(frame.railwayNetGridCanvas.animationController!!.isActive).isFalse()
			}
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("#1072: startSimulation restarts animation after a previous STOPPED pause")
	fun startSimulationRestartsPausedAnimation() {
		val context = createMockShuntingContext()
		context.holdRunUntilInterrupted()
		try {
			SwingUtilities.invokeAndWait {
				frame.setContext(context)
				frame.startSimulation()
				assertThat(frame.railwayNetGridCanvas.animationController!!.isActive).isTrue()
			}
			// Issue #1586: a Start waits for the stopped run's STOPPED.
			frame.stopSimulationAndAwaitStopped()
			SwingUtilities.invokeAndWait {
				assertThat(frame.railwayNetGridCanvas.animationController!!.isActive).isFalse()
				// Same context, same AnimationController instance: ensureAnimationRunning restarts it.
				frame.startSimulation()
				assertThat(frame.railwayNetGridCanvas.animationController!!.isActive).isTrue()
			}
		} finally {
			frame.stopSimulationAndAwaitStopped()
			context.close()
		}
	}

	/**
	 * Keeps each run of this context alive until [Frame.stopSimulation] interrupts it, and returns a
	 * latch released when the first run has started.
	 *
	 * [cz.vutbr.fit.interlockSim.testutil.MockSimulationContext.run] returns at once, so without this
	 * every run completes naturally within milliseconds and its STOPPED transition pauses the
	 * animation before a test can observe the running state or take the manual-stop path. The
	 * listener blocks the simulation thread on the run-start event; [SimulationController.stop]
	 * interrupts that thread, and because it clears the runner first, the monitor thread emits no
	 * second (natural) STOPPED. The wait is bounded so a missed interrupt cannot hang the suite.
	 */
	private fun SimulationContext.holdRunUntilInterrupted(): CountDownLatch {
		val running = CountDownLatch(1)
		addPropertyChangeListener { event ->
			if (event.propertyName == "frozen" && !SwingUtilities.isEventDispatchThread()) {
				running.countDown()
				try {
					Thread.sleep(RUN_HOLD_MAX_MS)
				} catch (e: InterruptedException) {
					Thread.currentThread().interrupt()
				}
			}
		}
		return running
	}

	private companion object {
		/** Upper bound for [holdRunUntilInterrupted]; longer than any test timeout in this class. */
		const val RUN_HOLD_MAX_MS = 30_000L
	}
}
