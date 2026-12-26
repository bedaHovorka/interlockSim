/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Start-paused test of a real run (Issue #1729 F1)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.isSuspendedInPause
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.testutil.waitUntil
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A run that [SimulationController.startPaused] begins paused holds at the runner's pause check before the FIRST event:
 * no control step has run while the runner's simulation thread is suspended in that wait
 * (`SimulationRunner.awaitIfPaused`, the kDisco `beforeEvent` hook), and the resume releases the run into its first
 * event (Issue #1729 F1).
 *
 * Real context (`ShuntingLoop` on the shunting station), like [PacedGuiRunTest]; the conditions decide, wall time does
 * not - the class timeout is the deadlock guard only.
 */
@Tag("integration-test")
@DisplayName("A run that starts paused holds before its first event (#1729)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SimulationControllerStartPausedIntegrationTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `a start-paused run simulates nothing before the resume releases it`() {
		val factory = get<SimulationContextFactory>()
		val ctx = TestFixtures.loadShuntingXml().use { factory.createContext(it) as DefaultSimulationContext }
		ctx.use { context ->
			context.getInOuts()
			val loop = ShuntingLoop(context, endTime = 12L, enableRealTimeSync = false)
			val controlSteps = AtomicInteger(0)
			loop.controlStepListener = ControlStepListener { controlSteps.incrementAndGet() }
			context.setMainProcess(loop)

			val completion = CountDownLatch(1)
			val controller = SimulationController(onCompleted = { completion.countDown() })
			controller.startPaused = true
			controller.start(context)
			val runner = requireNotNull(controller.runner)
			assertThat(runner.isPaused, name = "paused before the first event").isTrue()

			// The runner's thread is named per SimulationRunner ("SimulationRunner-sim...", pinned by
			// PacedGuiRunTest): discover it once, then poll only its stack.
			var simThread: Thread? = null
			waitUntil {
				simThread =
					Thread.getAllStackTraces().keys.firstOrNull {
						it.isAlive && it.name.startsWith(SIM_THREAD_PREFIX)
					}
				simThread != null
			}
			val sim = requireNotNull(simThread)
			waitUntil { isSuspendedInPause(sim) }
			assertThat(controlSteps.get(), name = "no control step while paused").isEqualTo(0)

			runner.speedMultiplier = 50.0
			runner.isPaused = false
			waitUntil { controlSteps.get() >= 1 }
			assertThat(runner.isRunning(), name = "the resume releases the run").isTrue()
			assertThat(completion.await(60, TimeUnit.SECONDS), name = "run completed").isTrue()
		}
	}
}

/** The name prefix of the runner's simulation thread (pinned by PacedGuiRunTest). */
private const val SIM_THREAD_PREFIX: String = "SimulationRunner-sim"
