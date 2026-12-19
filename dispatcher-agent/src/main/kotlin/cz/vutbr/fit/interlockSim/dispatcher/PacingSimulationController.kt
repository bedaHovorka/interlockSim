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

import cz.vutbr.fit.interlockSim.context.RateThrottle
import cz.vutbr.fit.interlockSim.context.SimulationController

/**
 * The R10 pacing controller of an LLM run (Issue #1618, ADR part 1 §4): a [SimulationController] decorator around the
 * run's own controller ([delegate]: the GUI's `SimulationRunner` or the headless `ThrottlingSimulationController`)
 * that throttles the simulation thread at the effective rate of [pacing], the smaller of the user's speed and the
 * paced rate.
 *
 * - **One throttle.** [throttle] goes through [rateThrottle] (the delegate's own throttle at another rate) once per
 *   call, never also through the delegate's plain throttle, and kDisco's `setThrottle` is not used: two throttles
 *   would pace twice.
 * - **The user's speed stays.** [currentSpeedMultiplier] is the delegate's: the controller never writes the speed
 *   the user set.
 * - **Never waits, never pauses (C1, C3).** Pause, step and resume calls are the delegate's, forwarded unchanged for
 *   the GUI's explicit pause; the controller itself calls none of them.
 * - **Watchdog budget (#1485).** [watchdogPace] uses [DispatcherPacing.minimumSpeed] (or the delegate's pace when that
 *   is slower), so a slow, legal, paced run does not fire the engine-liveness trigger.
 *
 * Used for the LLM arm only; the rule-based arms, the scripted twins, the replay and `:fast-sim` keep their own
 * throttle.
 *
 * @since Issue #1618 (Goal 9B SP6.4)
 */
class PacingSimulationController(
	/** The run's own controller: the user's speed, the pause and the step requests. */
	val delegate: SimulationController,
	private val rateThrottle: RateThrottle,
	val pacing: DispatcherPacing
) : SimulationController {
	override suspend fun awaitIfPaused() {
		delegate.awaitIfPaused()
	}

	/** Throttles [simDeltaSeconds] at the effective rate of [pacing] (simulation thread). */
	override fun throttle(simDeltaSeconds: Double) {
		if (simDeltaSeconds <= 0.0) return
		rateThrottle.throttleAt(simDeltaSeconds, pacing.effectiveRate(simDeltaSeconds, delegate.currentSpeedMultiplier()))
	}

	override fun isPaused(): Boolean = delegate.isPaused()

	override fun pollStepEvent(): Boolean = delegate.pollStepEvent()

	override fun pollStepTime(): Double? = delegate.pollStepTime()

	override fun requestPause() {
		delegate.requestPause()
	}

	override fun requestResume() {
		delegate.requestResume()
	}

	/** The user's speed, unchanged by pacing. */
	override fun currentSpeedMultiplier(): Double = delegate.currentSpeedMultiplier()

	/**
	 * Wall seconds per simulated second at the minimum paced speed (ADR part 1 §4, #1485), or the delegate's own pace
	 * when that is slower (a user's speed below the paced minimum).
	 */
	override fun watchdogPace(): Double = maxOf(1.0 / pacing.minimumSpeed, delegate.watchdogPace())

	override fun isWallClockExempt(): Boolean = delegate.isWallClockExempt()
}
