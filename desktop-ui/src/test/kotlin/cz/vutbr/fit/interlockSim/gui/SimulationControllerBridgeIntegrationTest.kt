/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Bridge integration test (Goal 7 / Issue #187): with real DefaultSimulationContext
	and a real ShuntingLoop, SimulationController.setSpeed must reach the live
	ShuntingLoop instance through DefaultSimulationContext.mainProcess and the
	SpeedControllable cast — closing the loop the user observed broken in
	`exampleGui shuntingLoop`.
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isCloseTo
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.SpeedControllable
import cz.vutbr.fit.interlockSim.testutil.IntegrationKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Timing (Issue #1533): the condition decides, wall time does not. [GUARD_SECONDS] is one deadlock
 * guard for every test of the class (`@Timeout` and the throttled run's completion wait); no
 * assertion bounds the simulated time a run reaches in a wall interval, so a loaded runner can
 * only make a test slower, never red.
 */
@Tag("integration-test")
@DisplayName("SimulationController -> ShuntingLoop bridge (real types)")
@Timeout(value = SimulationControllerBridgeIntegrationTest.GUARD_SECONDS, unit = TimeUnit.SECONDS)
class SimulationControllerBridgeIntegrationTest : IntegrationKoinTestBase() {
	internal companion object {
		/** Deadlock guard only: under a 25 % CPU quota the cold throttled run took 7.2 s (#1533). */
		const val GUARD_SECONDS = 60L

		/** Poll interval of the mid-run read; not a bound, only the polling cadence. */
		private const val POLL_MS = 100L

		/** Simulated end time of the throttled run, in seconds. */
		private const val PACED_END_TIME = 20L
	}

	@Test
	@DisplayName("Real ShuntingLoop is recognised as SpeedControllable via mainProcess")
	fun realShuntingLoopIsRecognizedAsSpeedControllable() {
		val factory = get<SimulationContextFactory>()
		val ctx = TestFixtures.loadShuntingXml().use { factory.createContext(it) as DefaultSimulationContext }

		ctx.use { context ->
			context.getInOuts()
			val loop = ShuntingLoop(context, 60L, enableRealTimeSync = true)
			context.setMainProcess(loop)

			val mainProcess = context.mainProcess
			assertThat(mainProcess).isSameInstanceAs(loop)
			assertThat(mainProcess is SpeedControllable).isTrue()

			val controllable = mainProcess as SpeedControllable
			controllable.speedMultiplier = 2.5
			// Same instance — RealTimeSynch on the simulation thread reads through
			// the same @Volatile-backed field on its next iteration.
			assertThat(loop.speedMultiplier).isEqualTo(2.5)
		}
	}

	@Test
	@DisplayName("controller.setSpeed propagates to live ShuntingLoop while simulation runs")
	fun controllerSetSpeedPropagatesToLiveShuntingLoop() {
		val factory = get<SimulationContextFactory>()
		val ctx = TestFixtures.loadShuntingXml().use { factory.createContext(it) as DefaultSimulationContext }

		ctx.use { context ->
			context.getInOuts()
			// Long simulated end time + real-time sync so the simulation thread is
			// active when we change speed. We stop() it explicitly in finally.
			val loop =
				ShuntingLoop(
					context,
					endTime = 600L,
					enableRealTimeSync = true,
					initialSpeedMultiplier = 1.0
				)
			context.setMainProcess(loop)

			val controller = SimulationController()
			try {
				controller.start(context)

				// SimulationController wires its `speedControllable` reference
				// synchronously inside start(), before launching the simulation thread,
				// so the bridge is live by the time we get here.
				controller.setSpeed(2.0)
				assertThat(loop.speedMultiplier).isEqualTo(2.0)

				controller.setSpeed(0.5)
				assertThat(loop.speedMultiplier).isEqualTo(0.5)

				controller.setSpeed(10.0)
				assertThat(loop.speedMultiplier).isEqualTo(10.0)
			} finally {
				controller.stop()
			}
		}
	}

	@Test
	@DisplayName("setSpeed before start applies on start() to the real ShuntingLoop")
	fun preStartSpeedAppliedToRealShuntingLoopOnStart() {
		val factory = get<SimulationContextFactory>()
		val ctx = TestFixtures.loadShuntingXml().use { factory.createContext(it) as DefaultSimulationContext }

		ctx.use { context ->
			context.getInOuts()
			val loop =
				ShuntingLoop(
					context,
					endTime = 600L,
					enableRealTimeSync = true,
					initialSpeedMultiplier = 1.0
				)
			context.setMainProcess(loop)

			val controller = SimulationController()
			try {
				controller.setSpeed(3.0)
				controller.start(context)

				assertThat(loop.speedMultiplier).isEqualTo(3.0)
			} finally {
				controller.stop()
			}
		}
	}

	@Test
	@DisplayName(
		"a throttled run publishes paced gaps from the simulation thread and the clock ends at the end time"
	)
	fun pacedSimulationTimeFollowsRealThrottledRun() {
		val factory = get<SimulationContextFactory>()
		val ctx = TestFixtures.loadShuntingXml().use { factory.createContext(it) as DefaultSimulationContext }

		ctx.use { context ->
			context.getInOuts()
			val loop = ShuntingLoop(context, endTime = PACED_END_TIME, enableRealTimeSync = false)
			context.setMainProcess(loop)

			// 20 simulated seconds at 10x pace ~2 wall seconds. `setSpeed` before `start`
			// applies the multiplier on the runner (see the pre-start test above).
			val completion = CountDownLatch(1)
			val controller = SimulationController(onCompleted = { completion.countDown() })
			controller.setSpeed(10.0)
			controller.start(context)
			val runner = requireNotNull(controller.runner) { "start() must keep the runner" }
			try {
				// Mid-run the simulation thread publishes its own authoritative gaps, so a later
				// read must advance (PR #1430 review: the unit tests only drove the throttle off
				// the run's thread).
				assertMidRunAdvances(runner, completion)

				// Natural completion: the last gap the simulation thread published ends at the
				// run's end time, and the runner object keeps it after the controller has
				// dropped its own reference. The controller's own completion notification
				// replaces a polling loop (the same event shape the controller tests use).
				assertThat(completion.await(GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
				assertThat(controller.isRunning()).isFalse()
				assertThat(runner.pacedSimulationTime()).isCloseTo(PACED_END_TIME.toDouble(), 1.0)
			} finally {
				controller.stop()
			}
		}
	}

	/**
	 * Polls the runner's paced time until it moved past its first read or the run completed, then
	 * asserts order only: `first < next <= end time`. How far the clock moved in a wall interval
	 * depends on the runner's load and is not asserted (Issue #1533); the class `@Timeout` is the
	 * only wall bound.
	 */
	private fun assertMidRunAdvances(
		runner: SimulationRunner,
		completion: CountDownLatch
	) {
		val first = runner.pacedSimulationTime()
		var next = first
		while (next <= first && completion.count > 0L) {
			Thread.sleep(POLL_MS)
			next = runner.pacedSimulationTime()
		}
		// One read after the loop: a run that completed between the last read and the check
		// still shows its final position.
		next = runner.pacedSimulationTime()
		assertThat(next).isGreaterThan(first)
		assertThat(next).isLessThanOrEqualTo(PACED_END_TIME.toDouble())
	}
}
