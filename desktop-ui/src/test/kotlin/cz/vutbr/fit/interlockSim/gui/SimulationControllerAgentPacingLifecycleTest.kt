/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Agent-pacing delegate lifecycle test (SP4.2 / Issue #564): with a real
	DefaultSimulationContext (real Koin scope binding DelegatingSimulationController),
	SimulationController.start must attach the live SimulationRunner as the delegate, and
	stop / natural completion must reset it to NoOpSimulationController — without leaking
	the previous runner across a stop+start cycle.
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.ksimulantenbande.kdisco.SimulationEvent
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DelegatingSimulationController
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.SpeedControllable
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.IntegrationKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.longRunningShuntingLoop
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.test.get
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import cz.vutbr.fit.interlockSim.context.SimulationController as CoreSimulationController

@Tag("integration-test")
@DisplayName("SimulationController — agent-pacing delegate lifecycle (SP4.2, #564)")
class SimulationControllerAgentPacingLifecycleTest : IntegrationKoinTestBase() {
	/**
	 * Builds a real [DefaultSimulationContext] with a long-running [ShuntingLoop] main process,
	 * mirroring [SimulationControllerBridgeIntegrationTest]. The long end time + real-time sync
	 * keep the simulation thread alive until the test explicitly stops it.
	 */
	private fun buildContext(): DefaultSimulationContext = longRunningShuntingLoop(get<SimulationContextFactory>())

	/** The scoped [DelegatingSimulationController] bound in this context's Koin scope. */
	private fun pacingDelegateOf(context: DefaultSimulationContext): CoreSimulationController =
		context.scope.get<DelegatingSimulationController>().delegate

	/** Polls until the monitor thread's finally block has nulled [SimulationController.runner]. */
	private fun awaitMonitorDetach(
		controller: SimulationController,
		timeoutMs: Long = HANG_GUARD_MILLIS
	) {
		val deadline = System.currentTimeMillis() + timeoutMs
		while (controller.runner != null && System.currentTimeMillis() < deadline) {
			Thread.sleep(20L)
		}
		assertThat(controller.runner).isNull()
	}

	/** Polls until the run's liveness flag flips (startAction runs on the sim thread). */
	private fun awaitLoopActive(
		loop: ShuntingLoop,
		timeoutMs: Long = HANG_GUARD_MILLIS
	) {
		val deadline = System.currentTimeMillis() + timeoutMs
		while (!loop.isSimActive() && System.currentTimeMillis() < deadline) {
			Thread.sleep(20L)
		}
		assertThat(loop.isSimActive()).isTrue()
	}

	@Test
	@DisplayName("start() attaches the live SimulationRunner as the pacing delegate")
	fun startAttachesLiveRunnerAsDelegate() {
		val context = buildContext()
		context.use {
			val controller = SimulationController()
			try {
				controller.start(it)

				assertThat(pacingDelegateOf(it)).isSameInstanceAs(controller.runner!!)
			} finally {
				controller.stopAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("stop() resets the pacing delegate to NoOpSimulationController")
	fun stopResetsDelegateToNoOp() {
		val context = buildContext()
		context.use {
			val controller = SimulationController()
			try {
				controller.start(it)
				assertThat(pacingDelegateOf(it)).isSameInstanceAs(controller.runner!!)

				controller.stopAndAwaitStopped()

				assertThat(pacingDelegateOf(it)).isSameInstanceAs(NoOpSimulationController)
			} finally {
				controller.stopAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("natural completion resets the pacing delegate to NoOpSimulationController")
	fun naturalCompletionResetsDelegateToNoOp() {
		val context = buildContext()
		context.use {
			val controller = SimulationController()
			try {
				controller.start(it)
				assertThat(pacingDelegateOf(it)).isSameInstanceAs(controller.runner!!)

				// Stop the runner directly (NOT controller.stop()) so `runner` stays non-null
				// and the monitor's `runner === newRunner` guard passes — exercising the
				// monitor-thread finally path that detaches the pacing delegate.
				controller.runner!!.stop()

				awaitMonitorDetach(controller)

				assertThat(pacingDelegateOf(it)).isSameInstanceAs(NoOpSimulationController)
			} finally {
				controller.stopAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("a start that fails before the run thread detaches the pacing delegate and the speed control (#2015)")
	fun failedStartDetachesPacingAndSpeedControl() {
		val real = buildContext()
		real.use { built ->
			val context = spyk(built)
			var attached: CoreSimulationController? = null
			every { context.prepareRunEnd() } answers {
				attached = pacingDelegateOf(built)
				throw AssertionError("no run end")
			}
			val loop = checkNotNull(context.mainProcess as? SpeedControllable) { "a speed controllable run" }
			val controller = SimulationController()

			assertFailure { controller.start(context) }.isInstanceOf(AssertionError::class)
			val speedAtFailure = loop.speedMultiplier
			controller.setSpeed(speedAtFailure * 2)

			assertThat(attached, name = "delegate during the start").isNotSameInstanceAs(NoOpSimulationController)
			assertThat(pacingDelegateOf(built), name = "delegate after").isSameInstanceAs(NoOpSimulationController)
			assertThat(loop.speedMultiplier, name = "speed of the run that never started").isEqualTo(speedAtFailure)
			assertThat(controller.runner).isNull()
		}
	}

	@Test
	@DisplayName("stop() + start() does not leak the previous runner as the pacing delegate")
	fun restartDoesNotLeakPreviousRunner() {
		val ctxA = buildContext()
		val ctxB = buildContext()
		val controller = SimulationController()
		try {
			controller.start(ctxA)
			val runnerA = controller.runner!!
			assertThat(pacingDelegateOf(ctxA)).isSameInstanceAs(runnerA)

			controller.stopAndAwaitStopped()
			assertThat(pacingDelegateOf(ctxA)).isSameInstanceAs(NoOpSimulationController)

			// Re-start on a fresh context: a new runner is created and attached to ctxB's
			// scoped DelegatingSimulationController; ctxA's delegate stays NoOp (no leak).
			controller.start(ctxB)
			val runnerB = controller.runner!!
			assertThat(runnerA).isNotSameInstanceAs(runnerB)
			assertThat(pacingDelegateOf(ctxB)).isSameInstanceAs(runnerB)
			assertThat(pacingDelegateOf(ctxA)).isSameInstanceAs(NoOpSimulationController)
		} finally {
			controller.stopAndAwaitStopped()
			ctxA.close()
			ctxB.close()
		}
	}

	@Test
	@DisplayName("stop() clears the ShuntingLoop liveness flag the dispatcher driver polls (#1032)")
	fun stopClearsShuntingLoopLivenessFlag() {
		val context = buildContext()
		context.use {
			val loop = requireNotNull(it.mainProcess) as ShuntingLoop
			val controller = SimulationController()
			try {
				controller.start(it)
				awaitLoopActive(loop)

				controller.stop()

				// The interrupt in stop() never reaches interLoopSleep's end-time branch,
				// so without the explicit clear this flag would stay true forever and the
				// dispatcher-agent driver would outlive the run (Issue #1032).
				assertThat(loop.isSimActive()).isFalse()
			} finally {
				controller.stopAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName(
		"an unrelated Throwable escaping the sim thread still clears the ShuntingLoop " +
			"liveness flag (#1032 PR #1071 review follow-up)"
	)
	fun exceptionalExitClearsShuntingLoopLivenessFlag() {
		val context = buildContext()
		context.use {
			val loop = requireNotNull(it.mainProcess) as ShuntingLoop
			val flagWasObservedActive = AtomicBoolean(false)
			val builtInDeliveriesWhileActive = AtomicInteger(0)
			// Simulate a component other than InOutWorker/Train (e.g. DispatchDecisionApplier)
			// letting an unexpected failure terminate the run without ever calling
			// context.errorStop(). onSimulationEvent listeners run directly in kDisco's
			// scheduler loop (SimulationContext.emit — not per-process-supervised, unlike a
			// ControlStepListener throw, which kDisco isolates to that one process), so this
			// throw escapes context.run() entirely — the exact gap SimulationRunner.kt's thread
			// body left open: its `catch (t: Throwable)` only logged such a failure, so
			// `signalStopped()` was never reached and the flag stayed `true` forever.
			// The context's delivery guard (#1361) contains a failure on a Custom payload only;
			// the built-in kDisco events this listener also throws on stay unguarded, so the
			// failure still escapes. The built-in count pins that escape path itself: the
			// assertion below demands at least one built-in delivery while the sim is active,
			// so a Custom-payload-only observation could not carry the pin (the guard
			// contains those).
			it.onSimulationEvent { event ->
				if (loop.isSimActive()) {
					if (event !is SimulationEvent.Custom) builtInDeliveriesWhileActive.incrementAndGet()
					flagWasObservedActive.set(true)
					throw IllegalStateException("simulated unrelated dispatcher failure")
				}
			}
			val controller = SimulationController()
			try {
				controller.start(it)

				awaitMonitorDetach(controller)

				assertThat(flagWasObservedActive.get()).isTrue()
				assertThat(builtInDeliveriesWhileActive.get(), "built-in kDisco events while active").isGreaterThan(0)
				assertThat(loop.isSimActive()).isFalse()
			} finally {
				controller.stopAndAwaitStopped()
			}
		}
	}
}
