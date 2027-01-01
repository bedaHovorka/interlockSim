/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Start-paused tests for SimulationController (Issue #1729 F1)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import cz.vutbr.fit.interlockSim.context.SimulationController as CoreSimulationController

/**
 * A run can begin paused (Issue #1729 F1): `exampleGui` started the simulation at once in AUTO, so an operator could
 * not set SEMI_AUTO before the first row. With [SimulationController.startPaused] the next run's runner is paused before
 * its thread starts, so it holds at the first before-event hook until Resume.
 */
@DisplayName("SimulationController start paused (#1729)")
class SimulationControllerStartPausedTest {
	private fun controller() = SimulationController(onStateChanged = {}, onSpeedChanged = {})

	private fun blockingContext(started: CountDownLatch): SimulationContext {
		val context: SimulationContext = mockk(relaxed = true)
		every { context.run(ofType<CoreSimulationController>()) } answers {
			started.countDown()
			// Untimed on purpose: the test stops the runner, which ends the thread that waits here.
			CountDownLatch(1).await()
		}
		return context
	}

	@Test
	@DisplayName("a run started with startPaused begins paused, and only the first run is held")
	fun startPausedHoldsOnlyTheNextRun() {
		val controller = controller()
		controller.startPaused = true
		val firstStarted = CountDownLatch(1)
		controller.start(blockingContext(firstStarted))

		assertThat(
			firstStarted.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS),
			name = "the first run entered run()"
		).isTrue()
		val first = controller.runner
		assertThat(first, name = "runner").isNotNull()
		assertThat(first!!.isPaused, name = "paused at start").isTrue()
		assertThat(controller.startPaused, name = "flag consumed").isFalse()

		first.isPaused = false
		controller.stopAndAwaitStopped()

		val secondStarted = CountDownLatch(1)
		controller.start(blockingContext(secondStarted))
		assertThat(
			secondStarted.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS),
			name = "the second run entered run()"
		).isTrue()
		assertThat(controller.runner!!.isPaused, name = "second run starts running").isFalse()
		controller.stopAndAwaitStopped()
	}
}
