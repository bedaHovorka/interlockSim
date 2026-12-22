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
 * Who decided a dispatching action or a command.
 *
 * Distinguishes the originating decision-maker so that the metrics and reporting layer can
 * correctly classify each tick. The run record counts the actions per author (`actionsByAuthor`, Issue #1476)
 * to answer "who decided this?" for any dispatched action. Issue #1620 removed the terminal fallback guard that
 * judged a run by these authors, with the rest of the Goal 10 reference loop (`DispatchTickLoop`) it ran in;
 * the values stay, so stored runs keep their meaning.
 *
 * | Value | Meaning |
 * |---|---|
 * | [LLM] | Action produced by the LLM emission strategy during a normal inference cycle. |
 * | [TIMEOUT_NOOP] | Budget deadline expired; the loop substituted a no-op automatically. |
 * | [RULE_BASED] | A rule-based arm's action — rule-based all the way, intentionally so. |
 * | [RULE_FALLBACK] | A rule-based fallback action. No fallback acts in an LLM run since #1413; kept so its reappearance is detectable. |
 * | [SAFETY_NET] | Forced admission — should be extinct; retained so its reappearance is detectable. |
 * | [OPERATOR] | Human operator override (SEMI_AUTO approval, MANUAL commands). |
 * | [EXPIRY] | The kernel's reservation expiry released a route by its clock (rows C1-C3 of #1475). |
 * | [ORPHAN_SWEEP] | The orphan reservation sweeper cancelled a route (rows C4-C6). |
 * | [EMERGENCY_SYSTEM] | The R9 emergency path restricted by itself (row C13). No code posts one today: an LLM emergency `cancel_route` carries [LLM]. |
 * | [WATCHDOG] | The #1485 watchdog stopped the run (row C14; producer: #1485). |
 *
 * **The full set (Issue #1476).** Every author other than [LLM] and [TIMEOUT_NOOP] breaks a clean run
 * (`CleanRunRule`). A low-level command inherits the author of its high-level parent
 * ([LowLevelCommand.author]). An action with no author goes to the unattributed counter
 * (`unattributedApplies`), never to a new value here. Scripted test commands carry [LLM]; the run-level
 * `commandSource` tells a scripted run from an LLM run. The four automatics' authors are counted through
 * `CountedAutomatic`, not through an `AttributedAction`: they do not pass through the action path. The issue
 * lists the set in another order; new values are appended so the ordinals of the stored ones do not move.
 * The run JSON spells authors by [name], so the move of this type to `:core` changed no stored value.
 *
 * **Why [RULE_BASED] ≠ [RULE_FALLBACK]:** a rule-based arm acts by design; a fallback acts because the LLM did
 * not. Conflating them would count every rule-based run as a fallback run.
 *
 * @since Issue #1478 in `:core` (moved from `:dispatcher-agent` `dispatcher.agents`, command-model ADR
 *   part 2 §2.4)
 */
enum class ActionAuthor {
	/** Action produced by the LLM emission strategy during a normal inference cycle. */
	LLM,

	/**
	 * Budget deadline expired; the loop substituted a no-op automatically.
	 * Always paired with a no-op — provably originates zero dispatching actions.
	 */
	TIMEOUT_NOOP,

	/**
	 * Action of a rule-based arm — rule-based all the way, intentionally so. **Not** a fallback.
	 */
	RULE_BASED,

	/**
	 * A rule-based fallback action taken because the LLM did not act. No fallback acts in an LLM run since
	 * Issue #1413, and Issue #1620 removed its last producer (the reference loop's fallback emission strategy);
	 * the value stays so stored runs keep their meaning and a reappearance is detectable.
	 */
	RULE_FALLBACK,

	/**
	 * Forced admission by a safety-net mechanism. Should be extinct; retained as a detectable author (it breaks
	 * a clean run, `CleanRunRule`).
	 */
	SAFETY_NET,

	/** Human operator approval via the SEMI_AUTO gateway. Legal, but disqualifies the run from the autonomous bar. */
	OPERATOR,

	/**
	 * The kernel's reservation expiry (`DefaultReservationExpiry`): a holding or a stalled tail released by
	 * its clock, also when another train's request triggered it (rows C1-C3 of #1475, Issue #1476).
	 */
	EXPIRY,

	/** The orphan reservation sweeper's stale, partial or phantom release (rows C4-C6, Issue #1476). */
	ORPHAN_SWEEP,

	/**
	 * A restricting command the R9 emergency path issued by itself (row C13, Issue #1476). The author exists and the
	 * emergency channel, the MANUAL author table, the recording and the replay all handle it, but no code posts one
	 * today: the V2 `cancel_route(route, emergency = true)` of the LLM posts an `EmergencyCancel` that carries
	 * [LLM] (Issue #1639), and it is replayed with that author (Issue #1735).
	 */
	EMERGENCY_SYSTEM,

	/**
	 * The #1485 watchdog's stop of the run (row C14, Issue #1476; producer: #1485, through
	 * `DefaultDispatcherRunRecorder.finish` on a watchdog end cause).
	 */
	WATCHDOG
}
