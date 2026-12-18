/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.runWithItsDispatcher
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The dispatcher failure bound ends a wired run (Issue #1585 PR 2, closing #1574): the bound reported by the driver
 * thread or the routing thread is turned into the run's end by the simulation thread at its next control step,
 * through `endRunByWatchdog` with [WatchdogStopCause.DISPATCHER_FAILURE_BOUND] (no cross-thread `Simulation.stop()`),
 * and the run's end cause is [RunEndCause.DISPATCHER_FAILURE_BOUND]. While the run is paused, the end waits for the
 * resume. The production wiring reports both threads' bounds to the context's runtime.
 *
 * The tests report the bound to the runtime directly, as the failing thread does; the waits are latches with a
 * bounded failure path, never thread timing.
 */
@Tag("integration-test")
@DisplayName("The dispatcher failure bound ends a wired run at its control step (#1585 / #1574)")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class DispatcherFailureBoundRunEndTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun shuntingLoop(): DefaultSimulationContext =
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			ExampleNames.SHUNTING_LOOP,
			END_TIME.toString()
		)

	@Test
	fun `a reported bound ends the run at its next control step with the failure-bound end cause`() {
		val context = shuntingLoop().tracked()
		val runtime = checkNotNull(context.scope.dispatcherRuntimeOrNull())
		runtime.reportFailureBound(IllegalStateException("the dispatcher thread failed too often"))

		val failure = runCatching { context.runWithItsDispatcher() }.exceptionOrNull()

		assertThat(failure).isNotNull().isInstanceOf(WatchdogStopException::class)
		val stop = failure as WatchdogStopException
		assertThat(stop.stopCause).isEqualTo(WatchdogStopCause.DISPATCHER_FAILURE_BOUND)
		assertThat(RunFailureEnd.of(stop).cause).isEqualTo(RunEndCause.DISPATCHER_FAILURE_BOUND)
		assertThat(stop.simTime < END_TIME, name = "ended before the end time").isTrue()
	}

	@Test
	fun `a bound reached while the run is paused ends it only after the resume`() {
		val context = shuntingLoop().tracked()
		val runtime = checkNotNull(context.scope.dispatcherRuntimeOrNull())
		val controller = ParkingController(parkAtCall = PARK_AT_CALL)
		val failure = AtomicReference<Throwable?>()
		val simulation =
			Thread({ failure.set(runCatching { context.runWithItsDispatcher(controller) }.exceptionOrNull()) }, "sim")
		simulation.start()

		check(controller.parked.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the run never paused" }
		runtime.reportFailureBound(IllegalStateException("the routing thread failed too often"))
		assertThat(simulation.isAlive, name = "run still going while paused").isTrue()
		assertThat(failure.get() == null, name = "no run end while paused").isTrue()
		controller.resume.countDown()
		simulation.join(GUARD_SECONDS * MILLIS)

		assertThat(simulation.isAlive, name = "simulation thread after the resume").isFalse()
		val stop = failure.get() as WatchdogStopException
		assertThat(stop.stopCause).isEqualTo(WatchdogStopCause.DISPATCHER_FAILURE_BOUND)
		assertThat(stop.simTime, name = "end time vs. pause time").isGreaterThanOrEqualTo(controller.parkedAt)
	}

	@Test
	fun `the wired driver loop reports its failure bound to the context's runtime`() {
		val context = shuntingLoop().tracked()
		val runtime = checkNotNull(context.scope.dispatcherRuntimeOrNull())
		val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull())

		@Suppress("UNCHECKED_CAST")
		val report =
			AgentDriverLoop::class.java
				.getDeclaredField("onFailureBound")
				.apply { isAccessible = true }
				.get(driverLoop) as (Throwable) -> Unit
		report(IllegalStateException("cycle failed"))

		assertThat(runtime.failureBoundReached, name = "bound reached").isTrue()
	}

	@Test
	fun `the wired routed pipeline of an LLM example reports its failure bound to the context's runtime`() {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopAIExample",
				ExampleNames.SHUNTING_LOOP_AI
			).tracked()
		val runtime = checkNotNull(context.scope.dispatcherRuntimeOrNull())
		val pipeline = checkNotNull(context.scope.publishedOrNull<RoutedPipeline>())

		pipeline.onFailureBound(IllegalStateException("routing failed"))

		assertThat(runtime.failureBoundReached, name = "bound reached").isTrue()
	}

	/**
	 * Parks the simulation thread at its [parkAtCall]-th pause check (at simulated time [parkedAt]), reports
	 * [isPaused] while parked (so the engine-liveness guard exempts the wait) and returns on [resume]; a missing
	 * resume fails the run after the guard.
	 */
	private class ParkingController(
		private val parkAtCall: Int
	) : SimulationController by NoOpSimulationController {
		val parked = CountDownLatch(1)
		val resume = CountDownLatch(1)
		private val calls = AtomicInteger(0)

		@Volatile
		private var paused = false

		@Volatile
		var parkedAt: Double = Double.NaN
			private set

		/** The simulated time, summed from the steps the context throttles (its time before each pause check). */
		private var simTime = 0.0

		override fun throttle(simDeltaSeconds: Double) {
			simTime += simDeltaSeconds
		}

		override suspend fun awaitIfPaused() {
			if (calls.incrementAndGet() != parkAtCall) return
			paused = true
			parkedAt = simTime
			parked.countDown()
			try {
				check(resume.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the test never resumed the run" }
			} finally {
				paused = false
			}
		}

		override fun isPaused(): Boolean = paused

		override fun isWallClockExempt(): Boolean = paused
	}

	private companion object {
		const val END_TIME = 60L
		const val PARK_AT_CALL = 20
		const val GUARD_SECONDS = 30L
		const val MILLIS = 1_000L
	}
}
