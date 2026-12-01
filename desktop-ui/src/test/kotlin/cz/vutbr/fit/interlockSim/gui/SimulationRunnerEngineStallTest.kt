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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.StallStartingMainProcess
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.SemiAutoApprovalGateway
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import kotlinx.coroutines.delay
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The GUI variant of the run watchdog's engine-liveness trigger (Issue #1485, ruling R5, R6 and R8): a run whose
 * simulated time stops and that does not return within the grace period is recorded as failed with
 * [EngineStalledException] and its simulation thread is abandoned -- the editor is never killed. Paused time and an
 * open SEMI_AUTO modal are exempt, and the budget follows the speed setting. The guard reads a fake clock that a
 * manual ticker advances, so the test does not wait for the 120 s floor.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SimulationRunnerEngineStallTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `a spinning run is recorded as engine stalled and its thread is abandoned, not the editor`() {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val context =
			checkNotNull(get<ExampleRegistry>().examples[example])(
				get<SimulationContextFactory>(),
				arrayOf("example", example, END_TIME)
			) as DefaultSimulationContext
		val spin = FaultInjectionProcessFixture.spinAt(SPIN_AT)
		context.setMainProcess(StallStartingMainProcess(spin))
		val fakeNanos = AtomicLong(0L)
		context.runHarnessSettings =
			RunHarnessSettings(
				clock = { fakeNanos.get() },
				ticker = {
					delay(1L)
					if (spin.stalled) fakeNanos.addAndGet(STEP_NANOS)
				}
			)
		val runner = SimulationRunner(context)
		try {
			runner.start()

			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
			while (runner.isRunning() && System.nanoTime() < deadline) Thread.sleep(POLL_MILLIS)

			assertThat(runner.isRunning(), name = "the runner let go of the spinning thread").isFalse()
			assertThat(runner.lastFailure is EngineStalledException, name = "last failure ${runner.lastFailure}").isTrue()
			// The last simulated time the run published: the step before the event that spins.
			val stalledAt = (runner.lastFailure as EngineStalledException).simTime
			assertThat(stalledAt in (SPIN_AT - 1.0)..SPIN_AT, name = "stalled at $stalledAt").isTrue()
			assertThat(context.runHarnessSettings.exitAction, name = "the GUI never exits the process").isNull()
			assertThat(simulationThreadAlive(), name = "the spinning thread is abandoned, not killed").isTrue()

			// Start again: the context refuses a second run while the abandoned one still executes in it.
			runner.start()
			val restartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
			while (runner.isRunning() && System.nanoTime() < restartDeadline) Thread.sleep(POLL_MILLIS)
			assertThat(runner.isRunning(), name = "the restarted runner ended at once").isFalse()
			assertFailure { context.run(runner) }
				.isInstanceOf(IllegalStateException::class)
				.hasMessage(
					"A previous run of this context is still executing (abandoned by the run watchdog); reload the network"
				)
		} finally {
			spin.release()
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
			while (simulationThreadAlive() && System.nanoTime() < deadline) Thread.sleep(POLL_MILLIS)
			context.close()
		}
	}

	@Test
	fun `the budget pace follows the speed, and a pause or an open SEMI_AUTO modal is exempt`() {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val context =
			checkNotNull(get<ExampleRegistry>().examples[example])(
				get<SimulationContextFactory>(),
				arrayOf("example", example, END_TIME)
			) as DefaultSimulationContext
		val stuck = FaultInjectionProcessFixture.stuckAt(SPIN_AT)
		context.setMainProcess(StallStartingMainProcess(stuck))
		// The real clock: the watchdog cannot fire within this test.
		val runner = SimulationRunner(context)
		runner.speedMultiplier = HALF_SPEED
		runner.requestPause()
		try {
			runner.start()

			assertThat(runner.watchdogPace(), name = "wall seconds per simulated second at 0.5x").isEqualTo(2.0)
			assertThat(runner.isWallClockExempt(), name = "paused").isTrue()
			runner.requestResume()
			assertThat(runner.isWallClockExempt(), name = "running, no modal").isFalse()
			val gateway = context.scope.get<SemiAutoApprovalGateway>()
			gateway.setApprover { runner.isWallClockExempt() }
			assertThat(gateway.approve(DispatchDecision.ApproveTrain("T1")), name = "while the modal is open").isTrue()
		} finally {
			runner.stop()
			context.close()
		}
	}

	private fun simulationThreadAlive(): Boolean =
		// Coroutine debug mode appends the running coroutine to the thread name.
		Thread.getAllStackTraces().keys.any { it.name.startsWith(SIMULATION_THREAD) && it.isAlive }

	private companion object {
		const val END_TIME = "600"
		const val SPIN_AT = 5.0
		const val STEP_NANOS = 10_000_000_000L
		const val WAIT_SECONDS = 30L
		const val POLL_MILLIS = 10L
		const val HALF_SPEED = 0.5
		const val SIMULATION_THREAD = "SimulationRunner-sim"
	}
}
