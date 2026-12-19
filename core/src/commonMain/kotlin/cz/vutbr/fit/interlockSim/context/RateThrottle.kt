/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

/**
 * A pacing [SimulationController] whose throttle can run at a rate other than its own speed (Issue #1618, the R10
 * pacing controller). The dispatcher's pacing decorator applies its rate through this throttle, so a paced run has one
 * throttle only and the speed the user set stays stored, untouched.
 *
 * Implemented by `ThrottlingSimulationController` (headless) and `SimulationRunner` (GUI); their own
 * [SimulationController.throttle] is `throttleAt(simDeltaSeconds, <own speed>)`.
 */
fun interface RateThrottle {
	/**
	 * Sleeps the wall time of [simDeltaSeconds] simulated seconds at [rate] (simulated seconds per wall second), on
	 * the calling thread. Zero or negative deltas are a no-op.
	 *
	 * @throws IllegalArgumentException when [rate] is not positive (see [requireThrottleRate])
	 */
	fun throttleAt(
		simDeltaSeconds: Double,
		rate: Double
	)

	companion object {
		/** The precondition of [throttleAt]: a rate that is not positive would sleep for ever or not at all. */
		fun requireThrottleRate(rate: Double) {
			require(rate > 0.0) { "The throttle rate must be > 0, was $rate" }
		}
	}
}
