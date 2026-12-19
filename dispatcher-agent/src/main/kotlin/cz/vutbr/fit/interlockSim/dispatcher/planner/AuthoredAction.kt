/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand

/**
 * Attribution metadata attached to every dispatching action (SP2c.20, Issue #843, Principle P7).
 *
 * Carries the full attribution identity for one action event — who made the decision, why,
 * what kind of decision it was, and which dispatcher tick originated it. Used in
 * [ActionOutcome] so both observer and metrics code can attribute results without looking back
 * at the planner's per-tick state.
 *
 * ## C7 gate
 *
 * [ActionAuthor.RULE_FALLBACK] and [ActionAuthor.SAFETY_NET] are the two C7-violating authors.
 * See [DispatcherRunSnapshot.c7Clean] for the run's `c7Clean` flag and [CleanRunRule] for the
 * clean-run rule of Issue #1476 that judges every author.
 *
 * ## Unattributed applies (`tickIndex = -1`)
 *
 * When the correlation map cannot find a registered entry for an applied
 * [cz.vutbr.fit.interlockSim.command.HighLevelCommand] (entry was evicted, reused across ticks, or
 * never registered), [author] is `null`, [tickIndex] is set to `-1` and the action is counted as an
 * `unattributedApply` in the metrics. This is never swallowed silently, and the action is never
 * credited to [ActionAuthor.LLM] or any other author (Issue #1477).
 *
 * @property author Decision-maker that produced this action; `null` when it is unknown (an
 *   unattributed apply).
 * @property reason Human-readable explanation of why [author] chose this action.
 * @property decisionKind Classification of the decision type (e.g. `"ApproveTrain"`,
 *   `"RequestRoute"`, `"NoOp"`, `"RULE_FALLBACK"`, `"SAFETY_NET"`).
 * @property tickIndex Dispatcher tick (0-based) that emitted this action; `-1` when the
 *   correlation map entry was unavailable at apply time.
 *
 * @since Issue #843 (SP2c.20 — Goal 10 action attribution + C7 violation gate)
 */
data class AuthoredAction(
	val author: ActionAuthor?,
	val reason: String,
	val decisionKind: String,
	val tickIndex: Long
) {
	/**
	 * Whether this action has no known author: a `null` [author], or the `-1` [tickIndex] of a
	 * missing correlation entry (Issue #1477). Every [ActionOutcomeSink] that counts by author uses
	 * this one rule, and counts an unattributed action under no author.
	 */
	val isUnattributed: Boolean get() = author == null || tickIndex == UNATTRIBUTED_TICK_INDEX

	companion object {
		/** The [tickIndex] of an action whose correlation entry was missing at apply time. */
		const val UNATTRIBUTED_TICK_INDEX: Long = -1L
	}
}
