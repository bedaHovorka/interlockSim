/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.ksimulantenbande.kdisco.Process
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The spin variant of [FaultInjectionProcessFixture] (Issue #1485): a kDisco process that holds until simulated
 * time [stallAt] and then never returns, so simulated time stops advancing -- the stuck run the engine-liveness
 * watchdog (trigger 1) must end. Build it with [FaultInjectionProcessFixture.stuckAt] or
 * [FaultInjectionProcessFixture.spinAt].
 *
 * - [Mode.STUCK] (cooperative): `while (true) { ensureActive(); hold(0.0) }`. Simulated time stands still while
 *   the body keeps handing control back to kDisco. The stall is ended by the kernel loop's own cancellation check,
 *   reached through `hold(0.0)`, not by the body's `ensureActive()`: kDisco runs process bodies under its own
 *   `SupervisorJob`, not under the job that runs `Simulation.run`, so the body never sees that job's cancellation
 *   (a bare `ensureActive()` spin would never end).
 *   An in-process test can run it; the test still needs `@Timeout(threadMode = SEPARATE_THREAD)` as its outer net.
 * - [Mode.SPIN]: a loop that never suspends and never checks for cancellation. Neither kDisco's `stop()` nor
 *   cancellation interrupts it: in a process of its own only the process exit after the grace period ends it
 *   (`WatchdogProcessExitChildJvmTest`). An in-process test that lets the watchdog abandon the spinning thread (the
 *   GUI) must [release] it afterwards, or the thread spins on for the rest of the test JVM.
 *
 * @param stallAt simulated time at which the body stops returning, at least 0
 * @param mode how the body stalls
 */
class StallingProcessFixture(
	val stallAt: Double,
	val mode: Mode
) : Process() {
	/** How the body stalls. */
	enum class Mode {
		/** Cooperative: checks for cancellation in its loop. */
		STUCK,

		/** Never suspends and never checks for cancellation. */
		SPIN
	}

	init {
		require(stallAt >= 0.0) { "stallAt must not be negative, got $stallAt" }
	}

	/** Whether the body has reached [stallAt] and stalls; readable from any thread. */
	@kotlin.concurrent.Volatile
	var stalled: Boolean = false
		private set

	/**
	 * Called on the body's own thread when it starts to stall, before it spins. A test sets it to capture that
	 * thread (`Thread.currentThread()`; this source set is common code) and so asserts on, and joins, the spinning
	 * thread itself rather than any thread of the same name.
	 */
	@kotlin.concurrent.Volatile
	var onStall: (() -> Unit)? = null

	@kotlin.concurrent.Volatile
	private var released: Boolean = false

	/** Ends a [Mode.SPIN] loop from another thread: the body then returns to kDisco. Test clean-up only. */
	fun release() {
		released = true
	}

	override suspend fun actions() {
		val activationTime = time()
		check(activationTime <= stallAt) {
			"Stalling fixture activated at simulated time $activationTime, after its target time $stallAt"
		}
		hold(stallAt - activationTime)
		onStall?.invoke()
		stalled = true
		when (mode) {
			Mode.STUCK -> {
				while (true) {
					currentCoroutineContext().ensureActive()
					hold(0.0)
				}
			}

			Mode.SPIN -> {
				spinUntil { released }
			}
		}
	}

	override fun toString(): String = "StallingProcessFixture($mode, stallAt=$stallAt)"

	private companion object {
		/** Spins until [done]; it neither suspends nor checks for cancellation. */
		fun spinUntil(done: () -> Boolean) {
			while (!done()) {
				// Busy wait on purpose: the stall under test.
			}
		}
	}
}
