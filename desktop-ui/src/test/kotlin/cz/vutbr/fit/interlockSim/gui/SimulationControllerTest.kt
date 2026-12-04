/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit tests for SimulationController (Issue #189)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.gui.animation.ControlPanel
import cz.vutbr.fit.interlockSim.testutil.flushEDT
import cz.vutbr.fit.interlockSim.testutil.pacedGapNanos
import cz.vutbr.fit.interlockSim.testutil.useMaxSpeedPacedClocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.coroutines.cancellation.CancellationException
import cz.vutbr.fit.interlockSim.context.SimulationController as CoreSimulationController

/**
 * Unit tests for [SimulationController].
 *
 * [SimulationController] encapsulates all simulation lifecycle logic extracted from
 * [Frame], enabling it to be tested headlessly (no X11 display required). [ControlPanel]
 * is a [javax.swing.JPanel] that can be created in headless mode.
 *
 * Covers:
 * - [SimulationController.start] creates and starts a [SimulationRunner]
 * - [SimulationController.start] enables the Stop button and updates status to "Running"
 * - [SimulationController.start] is idempotent while runner is alive
 * - [SimulationController.stop] interrupts the runner and disables the Stop button
 * - [SimulationController.stop] is a no-op when nothing is running
 * - Monitor thread invokes [onCompleted] callback when simulation finishes naturally
 * - Monitor thread updates ControlPanel to "Stopped" after natural completion
 * - [SimulationController.isRunning] reflects the runner state correctly
 * - [SimulationController.runner] field is null before start and after stop
 * - Race condition fix: [SimulationRunner.start] is called before the monitor thread
 * - Stale-monitor fix: stop+start does not let old monitor clobber new run's panel state
 */
@DisplayName("SimulationController")
class SimulationControllerTest {
	private lateinit var controlPanel: ControlPanel
	private lateinit var context: SimulationContext
	private lateinit var context2: SimulationContext

	@BeforeEach
	fun setUp() {
		// ControlPanel is a JPanel subclass; creating it requires the EDT in strict Swing
		// environments. mockk does not require EDT.
		SwingUtilities.invokeAndWait {
			controlPanel = ControlPanel()
		}
		context = mockk(relaxed = true)
		context2 = mockk(relaxed = true)
	}

	// ── start: Stop button ────────────────────────────────────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("start enables stop button while simulation is running")
	fun startEnablesStopButton() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)

		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		SwingUtilities.invokeAndWait {
			assertThat(findStopButton()!!.isEnabled).isTrue()
		}

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("stop disables stop button")
	fun stopDisablesStopButton() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.stop()
		blockSim.countDown()

		SwingUtilities.invokeAndWait {
			assertThat(findStopButton()!!.isEnabled).isFalse()
		}
	}

	// ── start: status label ───────────────────────────────────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("start sets status label to Running")
	fun startSetsStatusRunning() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		SwingUtilities.invokeAndWait {
			assertThat(findStatusLabel()!!.text).isEqualTo("Status: Running")
		}

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("stop sets status label to Stopped")
	fun stopSetsStatusStopped() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.stop()
		blockSim.countDown()

		SwingUtilities.invokeAndWait {
			assertThat(findStatusLabel()!!.text).isEqualTo("Status: Stopped")
		}
	}

	// ── isRunning ─────────────────────────────────────────────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("isRunning returns true while simulation thread is alive")
	fun isRunningTrueWhileSimRunning() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		assertThat(controller.isRunning()).isTrue()

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	@DisplayName("isRunning returns false before start is called")
	fun isRunningFalseBeforeStart() {
		val controller = createController()
		assertThat(controller.isRunning()).isFalse()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("isRunning returns false after stop")
	fun isRunningFalseAfterStop() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		controller.stop()
		blockSim.countDown()

		assertThat(controller.isRunning()).isFalse()
	}

	// ── stop no-op ────────────────────────────────────────────────────────────

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	@DisplayName("stop is a no-op when nothing is running")
	fun stopNoOpWhenNotRunning() {
		val controller = createController()
		controller.stop() // must not throw
		controller.stop()
		assertThat(controller.isRunning()).isFalse()
	}

	// ── idempotent start ──────────────────────────────────────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("start is idempotent — second call while running is a no-op")
	fun startIdempotent() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		var runCount = 0
		every { context.run(ofType<CoreSimulationController>()) } answers {
			runCount++
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.start(context)
		controller.start(context)

		blockSim.countDown()
		controller.stop()

		assertThat(runCount).isEqualTo(1)
	}

	// ── runner field ──────────────────────────────────────────────────────────

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	@DisplayName("runner is null before start")
	fun runnerNullBeforeStart() {
		val controller = createController()
		assertThat(controller.runner).isNull()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("runner is non-null while running")
	fun runnerNonNullWhileRunning() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		assertThat(controller.runner).isNotNull()

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("runner is null after stop")
	fun runnerNullAfterStop() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		controller.stop()
		blockSim.countDown()

		assertThat(controller.runner).isNull()
	}

	// ── lastStopWasNatural (SP2c.22 follow-up, Issue #845) ────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("lastStopWasNatural is false after an explicit stop()")
	fun lastStopWasNaturalFalseAfterExplicitStop() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		controller.stop()
		blockSim.countDown()

		assertThat(controller.lastStopWasNatural).isFalse()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("lastStopWasNatural is true after the simulation finishes on its own")
	fun lastStopWasNaturalTrueAfterNaturalFinish() {
		val completedLatch = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers { /* returns immediately */ }

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		assertThat(controller.lastStopWasNatural).isTrue()
	}

	// ── lastRunFailure (Issue #1112: a GUI run a process failure ended) ──────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a run that ended with a ProcessFailedException keeps it as the last run failure")
	fun processFailureIsKeptAsTheLastRunFailure() {
		val completedLatch = CountDownLatch(1)
		val failure = ProcessFailedException(IllegalStateException("fault injected by the test"), "T1")
		every { context.run(ofType<CoreSimulationController>()) } throws failure

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		assertThat(controller.lastRunFailure).isSameInstanceAs(failure)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a run-end cancellation that carries a process failure as suppressed records PROCESS_FAILED")
	fun runEndCancellationCarryingAProcessFailureIsProcessFailed() {
		val completedLatch = CountDownLatch(1)
		val failure = ProcessFailedException(IllegalStateException("fault injected by the test"), "T1")
		// As endRun does when a run-end listener cancels after the run failed (Issue #1324).
		val cancellation = CancellationException("run-end cancellation injected by the test").apply { addSuppressed(failure) }
		every { context.run(ofType<CoreSimulationController>()) } throws cancellation

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		assertThat(controller.lastRunFailure).isSameInstanceAs(failure)
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastStopWasNatural, controller.lastRunFailure))
			.isEqualTo(RunEndCause.PROCESS_FAILED)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a run that ended on its own without a failure has no last run failure")
	fun naturalFinishHasNoLastRunFailure() {
		val completedLatch = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers { /* returns immediately */ }

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		assertThat(controller.lastRunFailure).isNull()
	}

	// ── the stop()-after-failure race (PR #1518 review) ───────────────────────

	/**
	 * PR #1518 review, second finding: `stop()` can run after the simulation thread has already
	 * failed but before the monitor thread publishes the `STOPPED` transition — the runner is still
	 * installed although [SimulationRunner.isRunning] is false. In that state the runner's
	 * [SimulationRunner.lastFailure] already holds the [ProcessFailedException] (or
	 * [cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException]), and the manual stop must
	 * publish it as the run's failure — the cause the run JSON records — not wipe it to
	 * [RunEndCause.MANUAL_STOP].
	 *
	 * The deterministic shape: the runner is started directly (not through
	 * [SimulationController.start], so no monitor thread exists to publish the transition) and the
	 * test waits for the simulation thread to fail and end before calling [SimulationController.stop].
	 * That reproduces the review's exact interleaving — a failed runner, no published transition —
	 * with no timing to lose.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a stop() after the simulation thread already failed keeps that run failure")
	fun stopAfterSimThreadFailedKeepsTheRunFailure() {
		val failure = ProcessFailedException(IllegalStateException("fault injected by the test"), "T1")
		every { context.run(ofType<CoreSimulationController>()) } throws failure

		val runner = SimulationRunner(context)
		val controller = createController()
		controller.runner = runner // internal setter seam (Issue #1331): no monitor thread is launched
		runner.start()
		awaitRunnerFailedAndEnded(runner, failure)

		controller.stop()

		assertThat(controller.runner).isNull()
		assertThat(controller.lastRunFailure, "captured run failure").isSameInstanceAs(failure)
		assertThat(controller.lastStopWasNatural).isFalse()
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastStopWasNatural, controller.lastRunFailure))
			.isEqualTo(RunEndCause.PROCESS_FAILED)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a genuine manual stop still records no last run failure")
	fun genuineManualStopRecordsNoRunFailure() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val runner = SimulationRunner(context)
		val controller = createController()
		controller.runner = runner
		runner.start()
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.stop()
		blockSim.countDown()

		assertThat(controller.lastRunFailure).isNull()
		assertThat(controller.lastStopWasNatural).isFalse()
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastStopWasNatural, controller.lastRunFailure))
			.isEqualTo(RunEndCause.MANUAL_STOP)
	}

	/**
	 * Pins the ordering the fix relies on: the failure is captured BEFORE
	 * [SimulationController.stop] interrupts the runner, so the captured value — null, in this
	 * test — is deterministic and independent of how far the interrupted thread has unwound when
	 * stop() returns. The interrupt a manual stop issues can itself surface from the dying run as
	 * a process failure and reach [SimulationRunner.lastFailure] after the stop; that one belongs
	 * to a run the user stopped, and the transition must still record [RunEndCause.MANUAL_STOP].
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a failure the stop() interrupt surfaces afterwards does not record a failure")
	fun interruptSurfacedFailureDoesNotTurnAManualStopIntoOne() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		val interruptFailure = ProcessFailedException(IllegalStateException("fault injected by the test"), "T1")
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			try {
				blockSim.await(10, TimeUnit.SECONDS)
			} catch (e: InterruptedException) {
				// What the run's unwinding can surface when the interrupt lands inside it: a failure
				// the failure lookup captures once the thread reaches SimulationRunner's own catch.
				throw interruptFailure
			}
		}

		val runner = SimulationRunner(context)
		val controller = createController()
		controller.runner = runner
		runner.start()
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.stop()
		awaitRunnerFailedAndEnded(runner, interruptFailure)

		assertThat(controller.lastRunFailure).isNull()
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastStopWasNatural, controller.lastRunFailure))
			.isEqualTo(RunEndCause.MANUAL_STOP)
	}

	private fun awaitRunnerFailedAndEnded(
		runner: SimulationRunner,
		failure: SimulationException?
	) {
		// Bounded wait for the simulation thread to fail and end: the runner writes lastFailure
		// before its finally clears the sim thread, so an ended thread implies the captured failure
		// is visible (it is @Volatile).
		var waitedMillis = 0
		while (runner.isRunning() && waitedMillis < 5_000) {
			Thread.sleep(5)
			waitedMillis += 5
		}
		assertThat(runner.isRunning(), "simulation thread ended").isFalse()
		assertThat(runner.lastFailure, "runner holds the failure").isSameInstanceAs(failure)
	}

	// ── lastRunFinalPacedTime (PR #1430 review: the clock's final position) ───

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("stop() captures the run's final paced time before the runner is cleared")
	fun stopCapturesFinalPacedTime() {
		val runner = SimulationRunner(context)
		var engineTime: Double? = 42.0
		var nowNanos = 0L
		runner.useMaxSpeedPacedClocks({ nowNanos }, { engineTime })
		runner.throttle(2.0)
		nowNanos += pacedGapNanos(2.0) * 10

		val controller = createController()
		controller.runner = runner // internal setter seam (Issue #1331): install the seeded runner
		controller.stop()

		// The capture is written once, before the runner clears: the value stays readable.
		assertThat(controller.runner).isNull()
		assertThat(controller.lastRunFinalPacedTime).isEqualTo(42.0)
		assertThat(controller.lastRunFinalPacedTime).isEqualTo(42.0)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("natural completion captures the run's final paced time on the monitor thread")
	fun naturalCompletionCapturesFinalPacedTime() {
		val completedLatch = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			// Simulate the run publishing its last authoritative gap on the simulation thread
			// before returning: the monitor then captures the runner's final paced position.
			val runner = firstArg<CoreSimulationController>()
			(runner as? SimulationRunner)?.let {
				var nowNanos = 0L
				it.useMaxSpeedPacedClocks({ nowNanos }, { 42.0 })
				it.throttle(2.0)
				nowNanos += pacedGapNanos(2.0) * 10
			}
		}

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		assertThat(controller.lastStopWasNatural).isTrue()
		assertThat(controller.runner).isNull()
		assertThat(controller.lastRunFinalPacedTime).isEqualTo(42.0)
	}

	// ── onCompleted callback ──────────────────────────────────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("onCompleted is invoked when simulation finishes naturally")
	fun onCompletedInvokedOnNaturalFinish() {
		val completedLatch = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers { /* returns immediately */ }

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("onCompleted resets ControlPanel status to Stopped after natural finish")
	fun onCompletedResetsPanelOnNaturalFinish() {
		val completedLatch = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers { /* returns immediately */ }

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		SwingUtilities.invokeAndWait { /* flush EDT */ }

		SwingUtilities.invokeAndWait {
			assertThat(findStopButton()!!.isEnabled).isFalse()
			assertThat(findStatusLabel()!!.text).isEqualTo("Status: Stopped")
		}
	}

	// ── context.run(ofType<CoreSimulationController>()) is called ───────────────────────────────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("start invokes context.run(ofType<CoreSimulationController>())")
	fun startInvokesContextRun() {
		every { context.run(ofType<CoreSimulationController>()) } answers { /* returns immediately */ }

		val completedLatch = CountDownLatch(1)
		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		verify { context.run(ofType<CoreSimulationController>()) }
	}

	// ── race condition fix: runner.start() called before monitor thread ────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("stop after start always interrupts the simulation (no race condition)")
	fun stopAlwaysInterruptsAfterStart() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)

		// Wait for simulation to actually start running.
		// Race condition being tested: in the old design, runner.start() was called
		// inside the monitor thread. If stop() was invoked before the monitor thread
		// ran, stop() would interrupt nothing and the simulation would still start
		// afterwards. The fix: runner.start() is called synchronously in start()
		// before the monitor thread is launched, so stop() always finds a live thread.
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		// stop() must always see a running thread (runner.start() was called synchronously)
		controller.stop()
		blockSim.countDown()

		assertThat(controller.isRunning()).isFalse()
	}

	// ── stale-monitor fix: stop+start doesn't let old monitor clobber new run ──

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("start-stop-start: old monitor does not clobber new run panel state")
	fun startStopStartStalemonitorSafe() {
		// First run: blocks until explicitly released
		val run1Started = CountDownLatch(1)
		val run1Block = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			run1Started.countDown()
			run1Block.await(10, TimeUnit.SECONDS)
		}

		// Second run: also blocks so we can assert on panel state while it is still running
		val run2Started = CountDownLatch(1)
		val run2Block = CountDownLatch(1)
		every { context2.run(ofType<CoreSimulationController>()) } answers {
			run2Started.countDown()
			run2Block.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()

		// Phase 1: start first simulation
		controller.start(context)
		assertThat(run1Started.await(5, TimeUnit.SECONDS)).isTrue()
		SwingUtilities.invokeAndWait {
			assertThat(findStatusLabel()!!.text).isEqualTo("Status: Running")
		}

		// Phase 2: stop first simulation, then immediately start second simulation.
		// The old monitor is still alive (run1Block not yet released).
		controller.stop()
		controller.start(context2)
		assertThat(run2Started.await(5, TimeUnit.SECONDS)).isTrue()

		// Phase 3: release first run's block — old monitor wakes up and fires invokeLater
		run1Block.countDown()

		// Give old monitor's invokeLater time to land on EDT (three flushes for safety)
		flushEDT(times = 3)

		// Panel must still show Running for the new run — old monitor must not clobber it
		SwingUtilities.invokeAndWait {
			assertThat(findStatusLabel()!!.text).isEqualTo("Status: Running")
			assertThat(findStopButton()!!.isEnabled).isTrue()
		}

		// Cleanup
		run2Block.countDown()
		controller.stop()
	}

	// ── setSpeed ──────────────────────────────────────────────────────────────

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	@DisplayName("setSpeed rejects value below MIN_SPEED")
	fun setSpeedBelowMinThrows() {
		val controller = createController()
		org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
			controller.setSpeed(SimulationRunner.MIN_SPEED - 0.001)
		}
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	@DisplayName("setSpeed rejects value above MAX_SPEED")
	fun setSpeedAboveMaxThrows() {
		val controller = createController()
		org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
			controller.setSpeed(SimulationRunner.MAX_SPEED + 0.001)
		}
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	@DisplayName("setSpeed accepts boundary values MIN_SPEED and MAX_SPEED")
	fun setSpeedAcceptsBoundaryValues() {
		val controller = createController()
		controller.setSpeed(SimulationRunner.MIN_SPEED)
		controller.setSpeed(SimulationRunner.MAX_SPEED)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("setSpeed applies immediately to an active runner")
	fun setSpeedAppliedImmediatelyToActiveRunner() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.setSpeed(2.0)
		assertThat(controller.runner!!.speedMultiplier).isEqualTo(2.0)

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("setSpeed before start is carried into the next start()")
	fun setSpeedCarriedIntoNextStart() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.setSpeed(0.5) // pre-select before start
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		assertThat(controller.runner!!.speedMultiplier).isEqualTo(0.5)

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("speed selection survives natural completion and is applied to the next start()")
	fun speedSelectionPersistsThroughNaturalCompletion() {
		val firstCompleted = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers { /* returns immediately — natural completion */ }

		val controller = createController(onCompleted = { firstCompleted.countDown() })
		controller.setSpeed(2.0)
		controller.start(context)

		// Wait for the first simulation to complete naturally
		assertThat(firstCompleted.await(5, TimeUnit.SECONDS)).isTrue()

		// Now start a second simulation (blocking so we can inspect runner speed)
		val started = CountDownLatch(1)
		val blockSecondSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSecondSim.await(10, TimeUnit.SECONDS)
		}
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		assertThat(controller.runner!!.speedMultiplier).isEqualTo(2.0)

		blockSecondSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("preselected speed is propagated to StatusBar when start() begins")
	fun preselectedSpeedPropagatesOnStart() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val statusBar = StatusBar()
		val controller = createController(statusBar = statusBar)
		controller.setSpeed(2.5)
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		flushEDT()

		SwingUtilities.invokeAndWait {
			assertThat(statusBar.speedIndicatorText()).isEqualTo("Speed: 2.5x")
			assertThat(statusBar.isSpeedIndicatorVisible()).isTrue()
		}

		blockSim.countDown()
		controller.stop()
	}

	// ── helpers ───────────────────────────────────────────────────────────────

	// ── toolBar / statusBar wiring ────────────────────────────────────────────

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("speed change on runner propagates to StatusBar speed indicator")
	fun speedChangePropagatesToStatusBar() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val statusBar = StatusBar()

		val controller = createController(statusBar = statusBar)
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		// Change speed via runner — this fires PROP_SPEED_MULTIPLIER
		controller.runner!!.speedMultiplier = 2.0

		// Flush EDT twice (listener calls invokeLater when not on EDT)
		flushEDT()

		SwingUtilities.invokeAndWait {
			assertThat(statusBar.speedIndicatorText()).isEqualTo("Speed: 2.0x")
			assertThat(statusBar.isSpeedIndicatorVisible()).isTrue()
			// Status message text must NOT be overwritten by the speed indicator
			assertThat(statusBar.text).doesNotContain("Speed:")
		}

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("stop resets StatusBar speed indicator to hidden")
	fun stopResetsStatusBarSpeedIndicator() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val statusBar = StatusBar()

		val controller = createController(statusBar = statusBar)
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		// Set non-default speed, then stop
		controller.runner!!.speedMultiplier = 3.0
		flushEDT()

		// stop() is called from test thread (not EDT), so invokeLater is used
		controller.stop()
		blockSim.countDown()
		flushEDT()

		SwingUtilities.invokeAndWait {
			assertThat(statusBar.isSpeedIndicatorVisible()).isFalse()
			assertThat(statusBar.speedIndicatorText()).isEqualTo("")
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("start shows simulation controls in ToolBar")
	fun startShowsToolBarSimulationControls() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val toolBar = mockk<ToolBar>(relaxed = true)
		val controller = createController(toolBar = toolBar)
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		SwingUtilities.invokeAndWait {
			verify(exactly = 1) { toolBar.showSimulationControls() }
		}

		blockSim.countDown()
		controller.stop()
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("stop hides simulation controls in ToolBar")
	fun stopHidesToolBarSimulationControls() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val toolBar = mockk<ToolBar>(relaxed = true)
		val controller = createController(toolBar = toolBar)
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.stop()
		blockSim.countDown()
		flushEDT()

		SwingUtilities.invokeAndWait {
			verify(exactly = 1) { toolBar.hideSimulationControls() }
		}
	}

	@Test
	@DisplayName("poll interval is responsive (≤ 200 ms)")
	fun pollIntervalIsResponsive() {
		assertThat(SimulationController.SIMULATION_POLL_INTERVAL_MS <= 200L).isTrue()
	}

	// ── helpers ───────────────────────────────────────────────────────────────

	private fun createController(
		toolBar: ToolBar? = null,
		statusBar: StatusBar? = null,
		onCompleted: () -> Unit = {}
	): SimulationController =
		SimulationController(
			onStateChanged = { state ->
				runOnEdtSync {
					when (state) {
						SimulationController.SimulationStatus.RUNNING -> {
							toolBar?.showSimulationControls()
							controlPanel.updateStatus(ControlPanel.SimulationStatus.RUNNING)
							controlPanel.setStopEnabled(true)
						}

						SimulationController.SimulationStatus.STOPPED -> {
							toolBar?.hideSimulationControls()
							controlPanel.setStopEnabled(false)
							controlPanel.updateStatus(ControlPanel.SimulationStatus.STOPPED)
						}
					}
				}
			},
			onSpeedChanged = { speed ->
				runOnEdtSync { statusBar?.updateSpeedIndicator(speed) }
			},
			onCompleted = onCompleted
		)

	/**
	 * Execute [action] on EDT synchronously for deterministic assertions in unit tests.
	 *
	 * Unlike the production callback wiring pattern (which dispatches asynchronously),
	 * this helper blocks until EDT work completes. That makes follow-up assertions
	 * observe final state without timing races.
	 */
	private fun runOnEdtSync(action: () -> Unit) {
		if (SwingUtilities.isEventDispatchThread()) {
			action()
		} else {
			SwingUtilities.invokeAndWait(action)
		}
	}

	private fun findStopButton(): JButton? =
		(0 until controlPanel.componentCount)
			.mapNotNull { controlPanel.getComponent(it) as? JButton }
			.firstOrNull { it.accessibleContext.accessibleName == ControlPanel.STOP_ACCESSIBLE_NAME }

	private fun findStatusLabel(): JLabel? =
		(0 until controlPanel.componentCount)
			.mapNotNull { controlPanel.getComponent(it) as? JLabel }
			.firstOrNull { it.text.startsWith("Status:") }
}
