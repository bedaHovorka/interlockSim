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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.Denial

/**
 * Outcome of [ActionValidator.validate] for one [DispatchAction] (SP2c.3, Issue #826).
 *
 * Exactly two subtypes exist:
 *
 * - [Valid] — the action passed all pre-execution checks and may be converted to a
 *   [cz.vutbr.fit.interlockSim.command.HighLevelCommand] and posted to a decision hand-off
 *   ([DecisionPoster]).
 * - [Rejected] — the action was rejected before any mutation occurred; [Rejected.denial]
 *   is the machine-readable reason the dispatcher can read on the next tick.
 *
 * @since Issue #826 (SP2c.3 — Goal 10)
 */
sealed interface ValidationVerdict {
	/**
	 * The action passed all [ActionValidator] checks and is safe to execute.
	 */
	data object Valid : ValidationVerdict

	/**
	 * The action was rejected by [ActionValidator].
	 *
	 * @property denial The typed pre-check denial (Issue #1461): its code, its detail and, for a
	 *   next-section refusal, the targets to request instead. A code without a legacy name
	 *   (`TARGET_NOT_TOWARD_OWN_EXIT`, `HOLDING_FOR_OWN_EXIT`) is carried here only.
	 */
	data class Rejected(
		val denial: Denial
	) : ValidationVerdict {
		/** A rejection that knows only its legacy [code] and [detail]. */
		constructor(code: RejectionCode, detail: String) : this(code.denialCode.bareDenial(detail))

		/**
		 * Machine-readable legacy reason code, the same code that will appear in the next tick's
		 * applied-outcomes channel (SP2c.17); `null` for a pre-check code new in #1464 that has no
		 * legacy name — never filed under another one.
		 */
		val code: RejectionCode? get() = RejectionCode.of(denial.code)

		/**
		 * Human-readable explanation. Never empty; always explains which field was invalid or which
		 * state constraint was violated.
		 */
		val detail: String get() = denial.detail
	}
}
