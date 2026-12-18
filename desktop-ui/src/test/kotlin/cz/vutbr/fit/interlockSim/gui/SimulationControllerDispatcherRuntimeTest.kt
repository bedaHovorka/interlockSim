/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.testutil.DispatcherThreads
import cz.vutbr.fit.interlockSim.testutil.IntegrationKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The GUI mode of the dispatcher runtime (Issue #1585): [SimulationController] runs the GUI example's dispatcher
 * thread for the run, and both a manual Stop and the natural end stop it, leaving no dispatcher thread alive.
 * Headless (no frame); the waits are conditions under the class timeout, a deadlock guard.
 */
@Tag("integration-test")
@DisplayName("SimulationController starts and stops the GUI example's dispatcher runtime (#1585)")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class SimulationControllerDispatcherRuntimeTest : IntegrationKoinTestBase() {
	private fun guiExample(endTime: Long): DefaultSimulationContext =
		createExampleContextFromMap(
			get<ExampleRegistry>().guiExamples,
			get<SimulationContextFactory>(),
			ExampleNames.SHUNTING_LOOP,
			endTime.toString()
		)

	private fun runtimeOf(context: DefaultSimulationContext): DispatcherRuntime =
		checkNotNull(context.scope.dispatcherRuntimeOrNull()) { "no dispatcher runtime published" }

	@Test
	fun `a manual stop stops the dispatcher runtime and its thread`() {
		val context = guiExample(LONG_END_TIME)
		val runtime = runtimeOf(context)
		val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull())
		val controller = SimulationController()
		try {
			controller.start(context)
			while (driverLoop.cycleCount == 0L) Thread.sleep(POLL_MILLIS)
			assertThat(runtime.isActive, name = "runtime flag while running").isTrue()
		} finally {
			controller.stop()
		}

		assertThat(runtime.isActive, name = "runtime flag after the stop").isFalse()
		assertThat(DispatcherThreads.joinAll(GUARD_MILLIS), name = "dispatcher threads alive").isEmpty()
	}

	@Test
	fun `the natural end of a GUI run stops the dispatcher runtime and its thread`() {
		val context = guiExample(SHORT_END_TIME)
		val runtime = runtimeOf(context)
		val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull())
		// The slowest pacing holds the run's end far behind the driver's first cycle (20 s at 0.1x = 200 s, past
		// the class timeout); only after that cycle does the run speed up to its natural end.
		val controller = SimulationController().apply { setSpeed(SimulationPacing.MIN_SPEED) }

		controller.start(context)
		while (driverLoop.cycleCount == 0L) Thread.sleep(POLL_MILLIS)
		controller.setSpeed(SimulationPacing.MAX_SPEED)
		while (controller.runner != null) Thread.sleep(POLL_MILLIS)

		assertThat(driverLoop.cycleCount, name = "driver cycles during the run").isGreaterThan(0L)
		assertThat(runtime.isActive, name = "runtime flag after the end").isFalse()
		assertThat(DispatcherThreads.joinAll(GUARD_MILLIS), name = "dispatcher threads alive").isEmpty()
	}

	private companion object {
		const val LONG_END_TIME = 3_600L
		const val SHORT_END_TIME = 20L
		const val POLL_MILLIS = 10L
		const val GUARD_MILLIS = 30_000L
	}
}
