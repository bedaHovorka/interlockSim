/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit tests for SimulationController (Issue #189)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.context.HostRunEnd
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
		controller.stopAndAwaitStopped()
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

		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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

		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()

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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
		blockSim.countDown()

		assertThat(controller.runner).isNull()
	}

	// ── lastRunEnd (SP2c.22 follow-up, Issue #845; one end cause, Issue #1586) ──

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("lastRunEnd is the user stop after an explicit stop()")
	fun lastRunEndIsTheUserStopAfterExplicitStop() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		controller.stopAndAwaitStopped()
		blockSim.countDown()

		assertThat(controller.lastRunEnd).isSameInstanceAs(HostRunEnd.USER_STOP)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("lastRunEnd is no user stop after the simulation finishes on its own")
	fun lastRunEndIsNoUserStopAfterNaturalFinish() {
		val completedLatch = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers { /* returns immediately */ }

		val controller = createController(onCompleted = { completedLatch.countDown() })
		controller.start(context)

		assertThat(completedLatch.await(5, TimeUnit.SECONDS)).isTrue()
		assertThat(controller.lastRunEnd?.stoppedByUser).isEqualTo(false)
	}

	// ── the failure in lastRunEnd (Issue #1112: a GUI run a process failure ended) ──────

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
		assertThat(controller.lastRunEnd?.failure).isSameInstanceAs(failure)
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
		assertThat(controller.lastRunEnd?.failure).isSameInstanceAs(failure)
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd)).isEqualTo(RunEndCause.PROCESS_FAILED)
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
		assertThat(controller.lastRunEnd?.failure).isNull()
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd)).isEqualTo(RunEndCause.NATURAL_COMPLETION)
	}

	// ── the stop()-after-failure race (PR #1518 review) and #1549 (Issue #1586) ──

	/**
	 * PR #1518 review, second finding: `stop()` can run after the simulation thread has already failed but before
	 * the monitor thread publishes the `STOPPED` transition. The failure was the run's first end cause, so the user
	 * stop written after it is ignored and the run stays [RunEndCause.PROCESS_FAILED] (Issue #1586: first writer
	 * wins). Deterministic: the runner is started directly (no monitor thread) and the test waits for the
	 * simulation thread to fail and end before calling [SimulationController.stop].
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
		awaitRunnerEnded(runner)

		controller.stop()

		assertThat(runner.runEnd.value?.failure, "the run's end cause").isSameInstanceAs(failure)
		assertThat(RunFailureEnd.guiRunEndCause(runner.runEnd.value)).isEqualTo(RunEndCause.PROCESS_FAILED)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a genuine manual stop records the user stop and no run failure")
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
		awaitRunnerEnded(runner)

		assertThat(runner.runEnd.value).isSameInstanceAs(HostRunEnd.USER_STOP)
		assertThat(RunFailureEnd.guiRunEndCause(runner.runEnd.value)).isEqualTo(RunEndCause.MANUAL_STOP)
	}

	/**
	 * Issue #1586 (closing #1549): the user stop writes the end cause before [SimulationRunner.stop] interrupts the
	 * run, so a failure that interrupt surfaces is never the first writer. The run body blocks on a latch and fails
	 * only on the interrupt; the stop gives [RunEndCause.MANUAL_STOP] and exactly one STOPPED emission, published by
	 * the monitor thread after the simulation thread ended. No sleep: the latch and the STOPPED latch order it.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a failure the stop() interrupt surfaces is not recorded: MANUAL_STOP and one STOPPED")
	fun interruptSurfacedFailureDoesNotTurnAManualStopIntoOne() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		val interruptFailure = ProcessFailedException(IllegalStateException("fault injected by the test"), "T1")
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			try {
				blockSim.await(10, TimeUnit.SECONDS)
			} catch (e: InterruptedException) {
				// What the run's unwinding can surface when the interrupt lands inside it.
				throw interruptFailure
			}
		}
		val stoppedEmissions = AtomicInteger()
		val stopped = CountDownLatch(1)
		val controller =
			SimulationController(onStateChanged = {
				if (it == SimulationController.SimulationStatus.STOPPED) {
					stoppedEmissions.incrementAndGet()
					stopped.countDown()
				}
			})
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.stop()
		controller.stop() // a second stop adds nothing
		assertThat(stopped.await(5, TimeUnit.SECONDS), "STOPPED published").isTrue()
		controller.awaitStopped()

		assertThat(controller.lastRunEnd).isSameInstanceAs(HostRunEnd.USER_STOP)
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd)).isEqualTo(RunEndCause.MANUAL_STOP)
		assertThat(stoppedEmissions.get(), "STOPPED emissions").isEqualTo(1)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("stop() returns at once and emits nothing; the monitor publishes STOPPED after the run ended")
	fun stopEmitsNothingItself() {
		val started = CountDownLatch(1)
		val release = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			// Ignores the interrupt until the test releases it: the run outlives the stop.
			while (release.count > 0L) {
				val _ = runCatching { release.await() }
			}
		}
		val states = CopyOnWriteArrayList<SimulationController.SimulationStatus>()
		val controller = SimulationController(onStateChanged = { states += it })
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

		controller.stop()

		assertThat(states.toList(), "states right after stop()").containsExactly(
			SimulationController.SimulationStatus.RUNNING
		)
		assertThat(controller.isRunning(), "the run outlives the stop").isTrue()
		release.countDown()
		controller.awaitStopped()
		assertThat(states.toList()).containsExactly(
			SimulationController.SimulationStatus.RUNNING,
			SimulationController.SimulationStatus.STOPPED
		)
		assertThat(controller.lastRunEnd).isSameInstanceAs(HostRunEnd.USER_STOP)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a Stop after the natural end records no user stop: one STOPPED, NATURAL_COMPLETION (Issue 1586)")
	fun stopAfterNaturalEndKeepsNaturalCompletion() {
		val runReturned = CountDownLatch(1)
		// Held until the runner was captured (#1673 review): since #1586 the monitor clears the runner after the
		// STOPPED callbacks, so a run that returned at once could leave no runner to read.
		val release = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			while (release.count > 0L) {
				val _ = runCatching { release.await() }
			}
			runReturned.countDown()
		}
		val stoppedEmissions = AtomicInteger()
		val controller =
			SimulationController(onStateChanged = {
				if (it == SimulationController.SimulationStatus.STOPPED) stoppedEmissions.incrementAndGet()
			})
		controller.start(context)
		val runner = checkNotNull(controller.runner)
		release.countDown()
		assertThat(runReturned.await(5, TimeUnit.SECONDS)).isTrue()
		awaitRunnerEnded(runner)

		controller.stop() // the run ended on its own already: the user stop is not the first writer

		controller.awaitStopped()
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd)).isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(stoppedEmissions.get(), "STOPPED emissions").isEqualTo(1)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a start before the previous run's STOPPED is refused (Issue 1586)")
	fun startDuringAStopIsRefused() {
		val started = CountDownLatch(1)
		val release = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			while (release.count > 0L) {
				val _ = runCatching { release.await() }
			}
		}
		every { context2.run(ofType<CoreSimulationController>()) } answers { }
		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		val first = controller.runner

		controller.stop()
		controller.start(context2)

		assertThat(controller.runner, "runner during the stop").isSameInstanceAs(first)
		release.countDown()
		controller.awaitStopped()
		verify(exactly = 0) { context2.run(ofType<CoreSimulationController>()) }
	}

	private fun awaitRunnerEnded(runner: SimulationRunner) {
		// Bounded wait for the simulation thread to end: every end-cause writer writes before its finally clears
		// the sim thread, so an ended thread implies the recorded cause is visible.
		var waitedMillis = 0
		while (runner.isRunning() && waitedMillis < 5_000) {
			Thread.sleep(5)
			waitedMillis += 5
		}
		assertThat(runner.isRunning(), "simulation thread ended").isFalse()
	}

	// ── lastRunFinalPacedTime (PR #1430 review: the clock's final position) ───

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the STOPPED of a stop() carries the run's final paced time")
	fun stopCapturesFinalPacedTime() {
		val started = CountDownLatch(1)
		val blockSim = CountDownLatch(1)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			(firstArg<CoreSimulationController>() as? SimulationRunner)?.let {
				var nowNanos = 0L
				it.useMaxSpeedPacedClocks({ nowNanos }, { 42.0 })
				it.throttle(2.0)
				nowNanos += pacedGapNanos(2.0) * 10
			}
			started.countDown()
			blockSim.await(10, TimeUnit.SECONDS)
		}

		val controller = createController()
		controller.start(context)
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
		controller.stopAndAwaitStopped()

		assertThat(controller.runner).isNull()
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
		// The runner clears only after the STOPPED callbacks returned (Issue #1586), so the latch the
		// onCompleted callback counts down can open while it is still installed.
		controller.awaitStopped()
		assertThat(controller.lastRunEnd?.stoppedByUser).isEqualTo(false)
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
		controller.stopAndAwaitStopped()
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

		// Phase 2: stop first simulation; the second start waits for its STOPPED (Issue #1586: a start before it
		// is refused, so the old run's STOPPED can never land on the new run).
		controller.stopAndAwaitStopped()
		run1Block.countDown()
		controller.start(context2)
		assertThat(run2Started.await(5, TimeUnit.SECONDS)).isTrue()

		// Phase 3: nothing of the old run is left to land on the EDT
		flushEDT(times = 3)

		// Panel must still show Running for the new run — old monitor must not clobber it
		SwingUtilities.invokeAndWait {
			assertThat(findStatusLabel()!!.text).isEqualTo("Status: Running")
			assertThat(findStopButton()!!.isEnabled).isTrue()
		}

		// Cleanup
		run2Block.countDown()
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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
		controller.awaitStopped() // the runner clears after the STOPPED callbacks (Issue #1586)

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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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
		controller.stopAndAwaitStopped()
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

		controller.stopAndAwaitStopped()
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
