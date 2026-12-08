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
 * @since Issue #1478 (Goal 9B SP5.5); `TrainLifecyclePort` takes it from #1483 on
 */
sealed interface HoldRelease {
	/** The give-way form: the hold ends once train [trainId] has cleared the point [clearOfName]. */
	data class AfterTrainClears(
		val trainId: String,
		val clearOfName: String
	) : HoldRelease

	/** The hold ends at the first control-step evaluation at or after [simTime] simulated seconds (fixtures). */
	data class AtSimTime(
		val simTime: Double
	) : HoldRelease

	/** The emergency form: no automatic release; only a `release_hold` outside the emergency channel ends it. */
	data object OnRelease : HoldRelease

	/**
	 * Transitional (#1480): a hold for [seconds] simulated seconds from the drain, today's
	 * `TrainLifecyclePort.holdTrain(train, seconds)`. #1483 converts it to [AtSimTime] and removes it.
	 */
	data class ForDuration(
		val seconds: Double
	) : HoldRelease
}
