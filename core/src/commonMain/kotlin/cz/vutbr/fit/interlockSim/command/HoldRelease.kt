/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

/**
 * When a hold at a signal ends (command-model ADR part 2 §2.5). The hold is evaluated at the control
 * step; no clock releases a hold except [AtSimTime].
 *
 * @since Issue #1478 (Goal 9B SP5.5); `TrainLifecyclePort.hold` takes it since Issue #1483
 */
sealed interface HoldRelease {
	/** The give-way form: the hold ends once train [trainId] has cleared the point [clearOfName]. */
	data class AfterTrainClears(
		val trainId: String,
		val clearOfName: String
	) : HoldRelease

	/**
	 * The hold ends at the first control-step evaluation at or after [simTime] simulated seconds (fixtures). A
	 * hold for d seconds committed at drain D is `AtSimTime(t_D + d)`, with t_D the simulated time at D.
	 */
	data class AtSimTime(
		val simTime: Double
	) : HoldRelease {
		init {
			require(simTime.isFinite() && simTime >= 0.0) { "simTime must be a finite time >= 0, was $simTime" }
		}
	}

	/** The emergency form: no automatic release; only a `release_hold` outside the emergency channel ends it. */
	data object OnRelease : HoldRelease
}
