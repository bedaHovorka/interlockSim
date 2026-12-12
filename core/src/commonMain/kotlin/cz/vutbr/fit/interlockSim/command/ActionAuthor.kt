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
 * correctly classify each tick. `TerminalFallbackGuard` (`:dispatcher-agent`) counts [TIMEOUT_NOOP]
 * ticks rather than watching for [RULE_FALLBACK] — `RunOutcome.Failed` is triggered by the LLM being
 * *absent* (timeouts/exceptions), not by the fallback emitting. `RunOutcome` is never marked
 * FAILED for a determinism run that is deliberately rule-based all the way through (the P10
 * gate). `DispatcherPreferenceStore` persists a per-run author-count summary to answer "who
 * decided this?" for any dispatched action.
 *
 * | Value | Meaning |
 * |---|---|
 * | [LLM] | Action produced by the LLM emission strategy during a normal inference cycle. |
 * | [TIMEOUT_NOOP] | Budget deadline expired; the loop substituted a no-op automatically. |
 * | [RULE_BASED] | A `RuleBasedEmissionStrategy` run — rule-based all the way, intentionally so. |
 * | [RULE_FALLBACK] | Post-engagement rule-based action: `TerminalFallbackGuard` has already marked the run FAILED; the rule engine runs to bring the simulation to a terminating state. Does **not** engage the guard on its own. |
 * | [SAFETY_NET] | Forced admission — should be extinct; retained so its reappearance is detectable. Engages `TerminalFallbackGuard` immediately with `FailureReason.SAFETY_NET_ENGAGED`. |
 * | [OPERATOR] | Human operator override (SEMI_AUTO approval, MANUAL commands). |
 * | [EXPIRY] | The kernel's reservation expiry released a route by its clock (rows C1-C3 of #1475). |
 * | [ORPHAN_SWEEP] | The orphan reservation sweeper cancelled a route (rows C4-C6). |
 * | [EMERGENCY_SYSTEM] | The R9 emergency path restricted by itself (row C13; no producer yet). |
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
 * **Why [RULE_BASED] ≠ [RULE_FALLBACK]:** conflating them would mark every rule-based
 * determinism run (the P10 gate) as FAILED — exactly the bug the `TerminalFallbackGuard` /
 * `RunOutcome.Failed` combination must avoid.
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
	 * Action produced by `RuleBasedEmissionStrategy` — rule-based all the way, intentionally so.
	 * **Not** a fallback; a run where all actions have this author stays `RunOutcome.Running`.
	 */
	RULE_BASED,

	/**
	 * Post-engagement action produced by the fallback emission strategy after
	 * `TerminalFallbackGuard` has engaged and marked the run `RunOutcome.Failed`.
	 *
	 * The run is already failed; the rule engine runs only so the simulation reaches a
	 * terminating state and artefacts are inspectable. This author is set by constructing a
	 * `RuleBasedEmissionStrategy` with `overrideAuthor = RULE_FALLBACK`.
	 * A `RULE_FALLBACK` action observed while the guard is *not* yet engaged does not by
	 * itself engage the guard — it is a post-engagement author, not a trigger. It only
	 * influences the engagement reason when [SAFETY_NET] also appears in the same tick
	 * record (RULE_FALLBACK priority — see `TerminalFallbackGuard`).
	 */
	RULE_FALLBACK,

	/**
	 * Forced admission by a safety-net mechanism. Should be extinct;
	 * retained as a detectable author so its reappearance sets `RunOutcome.Failed`
	 * with `FailureReason.SAFETY_NET_ENGAGED` via `TerminalFallbackGuard`.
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

	/** A restricting command the R9 emergency path issued by itself (row C13; no producer yet, Issue #1476). */
	EMERGENCY_SYSTEM,

	/**
	 * The #1485 watchdog's stop of the run (row C14, Issue #1476; producer: #1485, through
	 * `DefaultDispatcherRunRecorder.finish` on a watchdog end cause).
	 */
	WATCHDOG
}
