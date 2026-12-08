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

	/** Clause (c) of [ShuntingLoop.hasActionableWork] (ADR part 1b O4): some held train has no route ahead. */
	fun hasHeldTrainWithoutRoute(): Boolean
}
