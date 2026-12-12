/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

/**
 * The dispatcher failure bound in the runtime (Issue #1585 PR 2, closing #1574): the thread that reaches the bound
 * only reports it; the simulation thread ends the run at its control step through
 * [SimulationEnvironment.endRunByWatchdog] with [WatchdogStopCause.DISPATCHER_FAILURE_BOUND]. No cross-thread
 * `Simulation.stop()`. A paused run runs no control step, so its end waits for the resume.
 */
class DispatcherRuntimeFailureBoundTest {
	private val env = mockk<SimulationEnvironment>(relaxed = true)

	@Test
	fun `without a report the control step does not end the run`() {
		val runtime = DispatcherRuntime()

		assertThat(runtime.endRunIfFailureBoundReached(env), name = "run ended").isFalse()

		verify(exactly = 0) { env.endRunByWatchdog(any()) }
	}

	@Test
	fun `a reported bound ends the run at the next control step with its own cause, once`() {
		val runtime = DispatcherRuntime()

		runtime.reportFailureBound(IllegalStateException("cycle failed"))

		assertThat(runtime.failureBoundReached, name = "bound reached").isTrue()
		assertThat(runtime.endRunIfFailureBoundReached(env), name = "run ended").isTrue()
		runtime.endRunIfFailureBoundReached(env)
		verify(exactly = 1) { env.endRunByWatchdog(WatchdogStopCause.DISPATCHER_FAILURE_BOUND) }
	}

	@Test
	fun `the routed pipeline installed on the runtime reports its routing thread's bound to it`() {
		val runtime = DispatcherRuntime()
		val pipeline = RoutedPipeline(snapshotSource = { DispatchLoopSnapshot.EMPTY })
		runtime.install(routed = pipeline) {}

		pipeline.onFailureBound(IllegalStateException("routing failed"))

		assertThat(runtime.failureBoundReached, name = "bound reached").isTrue()
	}

	@Test
	fun `the stop of the runtime ends the run of its direct hand-off`() {
		val runtime = DispatcherRuntime()
		val handOff = DirectDecisionHandOff()
		runtime.install(handOff = handOff) {}

		runtime.stop()

		assertThat(handOff.isRunEnded, name = "hand-off run ended").isTrue()
	}
}
