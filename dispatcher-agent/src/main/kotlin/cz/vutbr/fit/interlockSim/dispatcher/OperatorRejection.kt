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

import cz.vutbr.fit.interlockSim.command.ActionAuthor

/**
 * One parent decision or command the operator rejected in its SEMI_AUTO row (Issue #1619, ruling F4). A reject is
 * not a denial: it publishes no refusal, no action outcome and no stamp. The run record counts it in
 * `operatorRejected`; #1630 renders it as the V2 outcome line "rejected by operator" (the V1 text stays byte-equal).
 *
 * @property commandType the decision's command type, as the outcome lines name it
 * @property trainId the decision's train
 * @property call the V2 call as the model made it, `null` for a V1 decision
 * @property author the author of the decision the operator rejected
 * @property id the command id of the decision, `null` when it had no correlation
 * @property tickIndex the cycle the decision came from, `null` when it had no correlation
 * @since Issue #1619 (Goal 9B SP6.5)
 */
data class OperatorRejection(
	val commandType: String,
	val trainId: String,
	val call: String?,
	val author: ActionAuthor?,
	val id: CommandId?,
	val tickIndex: Long?
)

/**
 * Receives each [OperatorRejection] on the simulation thread, at the drain after the operator's Reject (Issue #1619).
 * Like [cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink] it must not log.
 *
 * @since Issue #1619 (Goal 9B SP6.5)
 */
fun interface OperatorRejectionSink {
	/** The operator rejected [rejection]. */
	fun onOperatorRejected(rejection: OperatorRejection)
}
