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

import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationController

/**
 * Late-bound pacing controller for the agent-driver loop (SP4.2, Issue #564).
 *
 * Closes the pacing gap between the wiring layer and the GUI runtime: the
 * [AgentLoopDriver] is constructed (and its [SimulationController] fixed) when the
 * simulation context is created, but the real pacing implementation — the GUI's
 * `SimulationRunner` — only exists once the user starts the simulation. This class
 * is wired into the driver up-front with [delegate] defaulting to
 * [NoOpSimulationController]; the GUI swaps in the live `SimulationRunner` when the
 * run starts and swaps [NoOpSimulationController] back in when it stops. The agent
 * loop is thereby **paced by the existing real-time sync via `SimulationRunner`**
 * (a held run sends no snapshot signal, Issue #1954) without the driver ever holding a reference to a
 * GUI class.
 *
 * ## Why pause-waiting polls instead of delegating [awaitIfPaused]
 *
 * `SimulationRunner.awaitIfPaused` **consumes** pending single-step requests — that
 * consumption belongs exclusively to the kDisco simulation thread's controlled event
 * loop. If the driver thread called it too, the driver could steal a step-event
 * intended to advance the simulation by one event, breaking GUI stepping. This
 * controller therefore never forwards [awaitIfPaused], [pollStepEvent], or
 * [pollStepTime] to the delegate; it waits out a pause by polling
 * [SimulationController.isPaused] (read-only) instead.
 *
 * Only a driver without a [SnapshotSignal] waits here (Issue #1954). The delegate reports paused also while a step
 * moves the simulation, and a step publishes new observations: a driver that sleeps through the pause misses them.
 *
 * This wait answers thread interruption, not coroutine cancellation, so a polling driver parked here at a live
 * paused runner would still hang a Stop in Pause (the pre-#1954 shape). Polling exists only in tests: every
 * production driver carries a snapshot signal.
 *
 * ## Threading
 *
 * [delegate] is `@Volatile`: it is written by the GUI/control thread
 * (`gui.SimulationController.start`/`stop`) and read by the dedicated
 * `dispatcher-agent-driver` daemon thread. Blocking `Thread.sleep` inside
 * [awaitIfPaused] is safe for the same reason `AgentLoopDriver` may block: the
 * driver runs on its own daemon thread, never on a shared coroutine pool
 * (SP0.5 invariant — the kDisco kernel never blocks on the driver).
 *
 * ## SonarCloud suppressions
 *
 * `@Suppress("kotlin:S6307")` — [awaitIfPaused] deliberately uses `Thread.sleep` (not
 * `delay()`); see its KDoc. It is `suspend` only because the [SimulationController] interface
 * forces it; the method blocks a dedicated daemon thread and handles interruption
 * cooperatively, which `delay()`/`CancellationException` cannot express without either
 * busy-spinning or exiting early.
 *
 * `@Suppress("kotlin:S6514")` — interface delegation `by` requires a stable expression, but
 * [delegate] is a `@Volatile var` swapped at runtime (NoOp ↔ live `SimulationRunner`); `by`
 * cannot follow a mutable target. The class also deliberately overrides
 * [pollStepEvent]/[pollStepTime] to NOT forward (they protect the sim thread's step-request
 * ownership), which `by` would undo.
 *
 * @see AgentLoopDriver
 * @see NoOpSimulationController
 * @since Issue #564 (SP4.2 — Goal 10 close the loop)
 */
@Suppress("kotlin:S6307", "kotlin:S6514")
class DelegatingSimulationController : SimulationController {
	/**
	 * Current pacing target. [NoOpSimulationController] until a live pacing controller
	 * (the GUI's `SimulationRunner`) is attached; reset to [NoOpSimulationController]
	 * when the simulation stops so the driver never paces against a dead runner.
	 */
	@Volatile
	var delegate: SimulationController = NoOpSimulationController

	/**
	 * Waits (by polling) while the [delegate] reports paused.
	 *
	 * Intentionally does NOT call `delegate.awaitIfPaused()` — see the class KDoc:
	 * the delegate's implementation may consume step requests that belong to the
	 * simulation thread. Returns promptly once the delegate resumes, or immediately
	 * if the driver thread is interrupted (interrupt status is preserved).
	 *
	 * Uses `Thread.sleep` (not `delay()`) deliberately: this `suspend` function is forced
	 * by the [SimulationController] interface contract, but it runs on the dedicated
	 * `dispatcher-agent-driver` daemon thread inside `runBlocking`. The poll-sleep +
	 * `catch (InterruptedException) { interrupt(); return }` pattern is the correct
	 * cooperative-interruption idiom for a blocking dedicated thread — on interrupt it
	 * stops sleeping and returns so the driver's `while (isSimActive())` loop can re-check.
	 * `delay()` would surface interruption as `CancellationException`, which cannot be
	 * swallowed (busy-spin risk inside a cancelled coroutine) nor cleanly propagated
	 * (would end the driver thread early instead of looping until `isSimActive()` is false).
	 * See the class-level `@Suppress("kotlin:S6307")`.
	 */
	override suspend fun awaitIfPaused() {
		while (delegate.isPaused()) {
			try {
				Thread.sleep(PAUSE_POLL_MS)
			} catch (_: InterruptedException) {
				Thread.currentThread().interrupt()
				return
			}
		}
	}

	/**
	 * Forwards wall-clock throttling to the [delegate].
	 *
	 * An interrupt during the delegate's sleep (e.g. simulation shutdown) is swallowed
	 * with the interrupt status preserved. The driver loop exits via its own
	 * `isSimActive()` check, not via this interrupt: preserving the flag lets any
	 * cooperative-shutdown check elsewhere observe it, while swallowing the exception
	 * keeps the driver from dying mid-throttle before it can re-check `isSimActive()`.
	 */
	override fun throttle(simDeltaSeconds: Double) {
		try {
			delegate.throttle(simDeltaSeconds)
		} catch (_: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	override fun isPaused(): Boolean = delegate.isPaused()

	/** Never consumes step-event requests — those belong to the simulation thread. */
	override fun pollStepEvent(): Boolean = false

	/** Never consumes step-time requests — those belong to the simulation thread. */
	override fun pollStepTime(): Double? = null

	override fun requestPause() {
		delegate.requestPause()
	}

	/**
	 * Forwards the resume request to the [delegate].
	 *
	 * Unlike [awaitIfPaused], [pollStepEvent], and [pollStepTime] — which are intentionally
	 * NOT forwarded to protect the simulation thread's exclusive ownership of step requests —
	 * a resume is **safe to forward**: it only clears the pause flag and wakes any parked
	 * simulation thread; it does not consume any step-event or step-time credit. Forwarding is
	 * therefore correct and necessary: without it, a `TickBudget`-shaped
	 * consumer that holds only a [cz.vutbr.fit.interlockSim.context.SimulationController] reference
	 * would have no way to release a pause it took, causing the simulation to park indefinitely.
	 *
	 * @since Issue #872 (SP2c.26 follow-up I1)
	 */
	override fun requestResume() {
		delegate.requestResume()
	}

	/**
	 * Forwards to the [delegate]'s active speed multiplier.
	 *
	 * With the default [NoOpSimulationController] delegate, this returns `1.0` — see
	 * [NoOpSimulationController.currentSpeedMultiplier].
	 *
	 * @since Issue #926 (Goal 10 Wave 2 — throttle double-count fix)
	 */
	override fun currentSpeedMultiplier(): Double = delegate.currentSpeedMultiplier()

	/** Delegated (Issue #1485): the watchdog budget follows the GUI's or the throttle's pace. */
	override fun watchdogPace(): Double = delegate.watchdogPace()

	/** Delegated (Issue #1485): a GUI pause is exempt from the watchdog's clock. */
	override fun isWallClockExempt(): Boolean = delegate.isWallClockExempt()

	companion object {
		/** Poll interval while waiting out a pause; coarse is fine: only a polling driver waits here. */
		private const val PAUSE_POLL_MS: Long = 10L
	}
}
