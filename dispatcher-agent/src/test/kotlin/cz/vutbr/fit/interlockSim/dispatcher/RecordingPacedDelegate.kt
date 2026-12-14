/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.context.RateThrottle
import cz.vutbr.fit.interlockSim.context.SimulationController

/**
 * A user-speed controller that records every call the pacing decorator makes on it (Issue #1618): the throttles at
 * a rate, the plain throttles, and every pause-related call. It never sleeps.
 */
internal class RecordingPacedDelegate(
	@Volatile var userSpeed: Double = 1.0
) : SimulationController,
	RateThrottle {
	/** `(simDelta, rate)` of each [throttleAt]. */
	val ratedThrottles = mutableListOf<Pair<Double, Double>>()
	val plainThrottles = mutableListOf<Double>()
	val pauseCalls = mutableListOf<String>()

	override fun throttleAt(
		simDeltaSeconds: Double,
		speedMultiplier: Double
	) {
		ratedThrottles += simDeltaSeconds to speedMultiplier
	}

	override suspend fun awaitIfPaused() {
		pauseCalls += "awaitIfPaused"
	}

	override fun throttle(simDeltaSeconds: Double) {
		plainThrottles += simDeltaSeconds
	}

	override fun isPaused(): Boolean = false

	override fun pollStepEvent(): Boolean = false

	override fun pollStepTime(): Double? = null

	override fun requestPause() {
		pauseCalls += "requestPause"
	}

	override fun requestResume() {
		pauseCalls += "requestResume"
	}

	override fun currentSpeedMultiplier(): Double = userSpeed

	override fun watchdogPace(): Double = 1.0 / userSpeed
}
