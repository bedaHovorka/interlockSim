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
import cz.vutbr.fit.interlockSim.command.HighLevelCommand

/**
 * Where a dispatcher puts the decisions it makes (Issue #1481): a rule-based arm's [DirectDecisionHandOff],
 * or the high-level hand-off of the LLM arm ([cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff]),
 * which collects one cycle's decisions and hands them to the routing thread as one batch.
 *
 * Called on the dispatcher thread; implementations are thread-safe and never block.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
interface DecisionPoster {
	/**
	 * Takes [decisions], every one by [author] for [reason].
	 *
	 * @return `true` when all of them were accepted; `false` when backpressure refused them all
	 */
	fun postAll(
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String = ""
	): Boolean
}
