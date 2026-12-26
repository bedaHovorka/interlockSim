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

import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.bareDenial
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage

/**
 * Complete outcome record for one [DispatchAction][cz.vutbr.fit.interlockSim.dispatcher.DispatchAction]
 * from emission through the full validate-and-apply pipeline (SP2c.20, Issue #843).
 *
 * Combines the lifecycle [phase] with the optional typed [denial] and the full [authored] metadata so any
 * downstream consumer (metrics, logging, replay) has everything it needs without looking back at per-tick
 * state.
 *
 * ## Phase semantics
 *
 * | [phase] | [denial] | Meaning |
 * |---|---|---|
 * | [ActionPhase.EMITTED] | `null` | Action entered the pipeline; not yet validated. |
 * | [ActionPhase.REJECTED_BY_VALIDATOR] | a `PRE_CHECK` denial | Validator rejected before queue post. |
 * | [ActionPhase.APPLIED] | `null` | Applied on sim thread, no apply-time failure. |
 * | [ActionPhase.APPLIED_THEN_FAILED] | a `COMMIT` denial | Applied, but sim refused the request. |
 *
 * ## A typed denial, with the legacy codes as views (Issue #1464, #1463 Q3 / KTL 7)
 *
 * [denial] replaces the two code fields of SP2c.20. [rejection] and [applyFailure] are now its schema-13
 * views: the legacy entry of the same name, `null` for a code new in #1464 (`UNRESOLVED_TRAIN`,
 * `ROUTE_SEARCH_INCONCLUSIVE`, ...). The secondary constructor keeps the SP2c.20 shape for callers that only
 * know a legacy code; it builds the code's [bareDenial].
 *
 * ## `ALL_PATHS_BLOCKED` is `APPLIED_THEN_FAILED`, not `REJECTED_BY_VALIDATOR`
 *
 * See [ActionPhase] for the rationale. The [ApplyFailureCode.ALL_PATHS_BLOCKED] code must
 * **not** be counted in the invalid-output rate (SP2c.20 gate); it is ordinary contention.
 *
 * @property phase Lifecycle stage of this action when the outcome was recorded.
 * @property denial The typed refusal: a `PRE_CHECK` denial exactly on [ActionPhase.REJECTED_BY_VALIDATOR], a
 *   `COMMIT` denial exactly on [ActionPhase.APPLIED_THEN_FAILED] (Issue #1464), `null` otherwise.
 * @property authored Full attribution metadata — who made the decision, why, what kind, which tick.
 * @property subject The command, train and endpoints of the action; `null` when the producer did not name them.
 * @property repeat The count of consecutive identical refusals of this train ([RepeatCounter]), stamped by
 *   [CompositeActionOutcomeSink]; `0` for an outcome without a denial, a `STALE_SNAPSHOT` one, or one that has
 *   not passed that sink. In production only the applier's commit-stage outcomes pass it: a tool (pre-check)
 *   rejection goes from `KoogAgentFactory` straight to the run recorder and keeps `0`, so this live value counts
 *   the commit refusals of a train only. The run JSON's `denials[].repeat` is the two-stage count: the recorder
 *   recounts it over its recorded order (Issue #1464).
 * @property refusedAt [RefusalPoint.TRANSLATION] for a refusal the translator decided at N (Issue #1572), counted
 *   apart in the run JSON's `translationRefusalsByCode` and `translationRefusalsByAuthor`; `null` otherwise.
 *
 * @since Issue #843 (SP2c.20 — Goal 10 action attribution + C7 violation gate)
 */
data class ActionOutcome(
	val phase: ActionPhase,
	val denial: Denial?,
	val authored: AuthoredAction,
	val subject: ActionSubject? = null,
	val repeat: Int = 0,
	val refusedAt: RefusalPoint? = null
) {
	/**
	 * The SP2c.20 shape: an outcome known only by its legacy code, carried as the code's [bareDenial].
	 *
	 * @throws IllegalArgumentException when both codes are set, or a code does not fit [phase]
	 */
	constructor(
		phase: ActionPhase,
		rejection: RejectionCode?,
		applyFailure: ApplyFailureCode?,
		authored: AuthoredAction
	) : this(phase, legacyDenial(rejection, applyFailure), authored)

	/** The pre-check [denial] under its legacy name; `null` when there is none or the code has no legacy name. */
	val rejection: RejectionCode?
		get() = denial?.takeIf { it.stage == DenialStage.PRE_CHECK }?.let { RejectionCode.of(it.code) }

	/** The commit [denial] under its legacy name; `null` when there is none or the code has no legacy name. */
	val applyFailure: ApplyFailureCode?
		get() = denial?.takeIf { it.stage == DenialStage.COMMIT }?.let { ApplyFailureCode.of(it.code) }

	init {
		// #1463 Q3 / KTL 7: PRE_CHECK <=> REJECTED_BY_VALIDATOR and COMMIT <=> APPLIED_THEN_FAILED, for a denial.
		// A refusal phase without a denial stays legal: an SP2c.20 caller may not know the code.
		denial?.let { refusal ->
			val expected =
				if (refusal.stage == DenialStage.PRE_CHECK) {
					ActionPhase.REJECTED_BY_VALIDATOR
				} else {
					ActionPhase.APPLIED_THEN_FAILED
				}
			require(phase == expected) {
				"a ${refusal.code} denial (stage ${refusal.stage}) needs phase $expected, not $phase"
			}
		}
		require(repeat >= 0) { "repeat must not be negative, was $repeat" }
	}

	private companion object {
		fun legacyDenial(
			rejection: RejectionCode?,
			applyFailure: ApplyFailureCode?
		): Denial? {
			require(rejection == null || applyFailure == null) { "rejection and applyFailure cannot both be non-null" }
			return rejection?.denialCode?.bareDenial() ?: applyFailure?.denialCode?.bareDenial()
		}
	}
}
