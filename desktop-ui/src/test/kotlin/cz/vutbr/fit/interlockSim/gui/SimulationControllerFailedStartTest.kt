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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.HOLD_GUARD_SECONDS
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import cz.vutbr.fit.interlockSim.context.SimulationController as CoreSimulationController

/** [SimulationController.start] when it throws (Issue #2015): nothing is left that would refuse a later start. */
@DisplayName("SimulationController: a start that throws (Issue #2015)")
class SimulationControllerFailedStartTest {
	private val context: SimulationContext = mockk(relaxed = true)
	private val later: SimulationContext = mockk(relaxed = true)
	private val blockSim = CountDownLatch(1)

	/** Releases a held run, also after a failed test. */
	@AfterEach
	fun releaseHold() {
		blockSim.countDown()
	}

	@Test
	fun `a runner start that throws keeps no runner, and a later Start works`() {
		every { context.scope } throws AssertionError("no scope")
		val controller = SimulationController()

		assertFailure { controller.start(context) }.isInstanceOf(AssertionError::class)
		assertThat(controller.runner, name = "runner after the failed start").isNull()

		assertLaterStartRuns(controller)
	}

	@Test
	fun `a start that throws keeps startPaused for the next start`() {
		every { context.scope } throws AssertionError("no scope")
		val controller = SimulationController()
		controller.startPaused = true

		assertFailure { controller.start(context) }.isInstanceOf(AssertionError::class)

		assertThat(controller.startPaused, name = "flag kept").isTrue()
	}

	@Test
	fun `a RUNNING callback failure is the recorded end of the run, not a user stop`() {
		every { context.run(ofType<CoreSimulationController>()) } answers {
			blockSim.await(HOLD_GUARD_SECONDS, TimeUnit.SECONDS)
		}
		val failure = EngineRetryBoundException(IllegalStateException("display"))
		val stopped = CountDownLatch(1)
		val controller =
			SimulationController(
				onStateChanged = { state ->
					if (state == SimulationController.SimulationStatus.RUNNING) throw failure
					stopped.countDown()
				}
			)

		assertFailure { controller.start(context) }.isInstanceOf(EngineRetryBoundException::class)

		assertThat(stopped.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "STOPPED published").isTrue()
		assertThat(controller.lastRunEnd?.failure, name = "recorded failure").isSameInstanceAs(failure)
		assertThat(controller.lastRunEnd?.stoppedByUser, name = "stopped by the user").isEqualTo(false)
	}

	@Test
	fun `a RUNNING callback that throws stops the run, STOPPED is published, and a later Start works`() {
		every { context.run(ofType<CoreSimulationController>()) } answers {
			blockSim.await(HOLD_GUARD_SECONDS, TimeUnit.SECONDS)
		}
		val stopped = CountDownLatch(1)
		var failRunning = true
		val controller =
			SimulationController(
				onStateChanged = { state ->
					if (state == SimulationController.SimulationStatus.STOPPED) {
						stopped.countDown()
					} else if (failRunning) {
						failRunning = false
						throw AssertionError("RUNNING callback failed")
					}
				}
			)

		assertFailure { controller.start(context) }.isInstanceOf(AssertionError::class)

		assertThat(stopped.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "STOPPED published").isTrue()
		awaitTrueWithin("the monitor did not clear the runner", HANG_GUARD_MILLIS) { controller.runner == null }
		assertThat(controller.lastRunEnd?.stoppedByUser, name = "stopped by the user").isEqualTo(false)
		val recorded = checkNotNull(controller.lastRunEnd?.failure) { "no recorded failure" }
		assertThat(recorded.cause).isNotNull().isInstanceOf(AssertionError::class)
		assertLaterStartRuns(controller)
	}

	@Test
	fun `a speed callback that throws in the monitor still clears the runner, and a later Start works`() {
		every { context.run(ofType<CoreSimulationController>()) } answers {
			blockSim.await(HOLD_GUARD_SECONDS, TimeUnit.SECONDS)
		}
		val speedCalls = AtomicInteger(0)
		val controller =
			SimulationController(
				onSpeedChanged = { _ ->
					// Only the first run's monitor reset throws: the announce of a later start must pass.
					if (speedCalls.incrementAndGet() == 2) throw AssertionError("speed callback failed")
				}
			)

		controller.start(context)
		blockSim.countDown()

		awaitTrueWithin("the monitor did not clear the runner", HANG_GUARD_MILLIS) { controller.runner == null }
		assertLaterStartRuns(controller)
	}

	private fun assertLaterStartRuns(controller: SimulationController) {
		val started = CountDownLatch(1)
		every { later.run(ofType<CoreSimulationController>()) } answers { started.countDown() }
		controller.start(later)
		assertThat(started.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the later run ran").isTrue()
		controller.stopAndAwaitStopped()
	}
}
