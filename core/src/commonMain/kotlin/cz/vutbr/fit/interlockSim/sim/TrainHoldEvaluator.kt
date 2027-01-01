/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.command.HoldRelease

/**
 * The hold table as [ShuntingLoop] sees it (command-model ADR part 2 §2.5): evaluated once per control step in
 * `ShuntingLoop.iteration`, after `expireStaleReservations` and before the tick's observation is published, so
 * the snapshot shows the released state. With an empty table both calls are no-ops.
 *
 * Implemented by `DefaultTrainLifecyclePort`, which the wiring installs as [ShuntingLoop.holdEvaluator].
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
interface TrainHoldEvaluator {
	/** Ends every hold whose release is due. Simulation thread, once per control step. */
	fun evaluateHolds()

	/** Clause (c) of [ShuntingLoop.hasActionableWork] (ADR part 1b O4): the held trains with no route ahead. */
	fun heldTrainsWithoutRoute(): List<String>

	/**
	 * Whether a hold is live on [trainId] now: the stall horizon of `Train.waitForPathOrReportStall` skips such a
	 * train (Issue #1580, owner ruling R31). Simulation thread only.
	 */
	fun isHeld(trainId: String): Boolean

	/**
	 * When the live hold of [trainId] ends, or `null` when the train is not held or its end is not known. The stall
	 * rule reads it: a hold backs a wait only while something other than a command ends it (Issue #1976).
	 * Simulation thread only.
	 */
	fun holdReleaseOf(trainId: String): HoldRelease? = null

	/**
	 * The simulated time at which the latest hold of [trainId] in this run ended, or `null` when none has ended:
	 * the stall horizon of the train is measured from the later of its wait start and this time (Issue #1580).
	 * Simulation thread only.
	 */
	fun holdEndedAt(trainId: String): Double?
}
