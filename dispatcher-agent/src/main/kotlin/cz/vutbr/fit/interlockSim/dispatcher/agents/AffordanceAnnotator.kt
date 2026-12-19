/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import cz.vutbr.fit.interlockSim.dispatcher.ActionValidator
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.ValidationVerdict
import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation

/**
 * Projects [ActionValidator] verdicts over the candidate set from
 * [ActionCandidateEnumerator] into a flat [List]<[Affordance]> (SP2c.4, Issue #827).
 *
 * **Non-production reference implementation (Issue #990).** This annotator has no production
 * construction site; the production LLM loop is
 * [AgentLoopDriver][cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver], wired in
 * `desktop-ui/.../ExampleRegistry.kt` `wireDispatcherAgent`, which does not build a
 * `RenderContext` or call [annotate] — its DECIDE step calls
 * [DispatcherPlanner.plan][cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner.plan]
 * instead (see "Wiring status" below). It was kept because
 * `DispatchTickLoop` — driven by the P10
 * determinism gate (`RuleBasedDispatcherDeterminismRunner`) and the `PausedClockSpikeHarness` /
 * `HeadlessPacingFeasibilityTest` timing harnesses — needed this annotator to build affordances
 * for `RenderContext`; Issue #1620 removed that loop and those harnesses, and Issue #1617 removes this class.
 * Its own unit tests (`AffordanceAnnotatorTest`) verify the zero-predicate-logic guarantee below.
 *
 * ## Zero predicate logic
 *
 * This class contains **no predicate logic of its own**. Every [Affordance.applicable] flag
 * and every [Affordance.reason] string is produced by delegating to [validator] verbatim.
 * There is no second implementation of any predicate, so the risk of the annotation drifting
 * from the validator (RC4) is closed **by construction** — the consistency property test
 * in `AffordanceAnnotatorTest` documents this and will start failing the instant someone
 * reimplements a predicate inside this class.
 *
 * ## Goal 9 C7 ruling — option (a)
 *
 * When a [ConflictHintLatch] is wired, blocked-train affordance reasons are augmented with
 * the latched conflict hint (e.g. `"blocked — … (blocked at kB by T-3)"`). The hint is
 * derived from [ConflictDetectedEvent][cz.vutbr.fit.interlockSim.sim.conflict.ConflictDetectedEvent]
 * events, not from any actuator or conflict-resolution path — Goal 9 becomes better-worded
 * perception. See [ConflictHintLatch] for latch lifecycle.
 *
 * ## Wiring status (SP2c.4 scope)
 *
 * This annotator is scaffolded but **not wired into the production agent loop** (see the
 * non-production notice above). `RenderContext` — the only consumer of the returned
 * `List<Affordance>` — is constructed only by test fixtures (`RendererFixtures`); the non-production
 * `DispatchTickLoop` reference loop (`runTick`) that also built one was removed by Issue #1620. The production
 * `AgentLoopDriver` DECIDE step calls `planner.plan(...)` and does not build a
 * `RenderContext` or call `annotate`. `ExampleRegistry.wireDispatcherAgent` also does not
 * register a [ConflictHintLatch] as a conflict listener, so in production nothing populates or
 * reads a latched conflict hint either (Goal 10 B2 amended by Issue #993).
 *
 * ## Output contract
 *
 * - No numbering, no selection semantics, no ordering by preference (C9 compliance).
 * - [Affordance.NO_OP] is always the **last** entry, regardless of other train state.
 * - `approve_train` entries appear before `request_route`/`cancel_route` pairs, matching
 *   [ActionCandidateEnumerator.enumerate] order.
 *
 * @param validator     Pure validator; called once per candidate — never mutated.
 * @param candidates    Candidate enumerator; called once per [annotate] call.
 * @param conflictHintLatch Optional latch that augments rejected `request_route` reasons
 *   with a conflict hint. Pass `null` (default) to disable hint augmentation.
 *
 * @since Issue #827 (SP2c.4 — Goal 10)
 */
class AffordanceAnnotator(
	private val validator: ActionValidator,
	private val candidates: ActionCandidateEnumerator,
	private val conflictHintLatch: ConflictHintLatch? = null
) {
	/**
	 * Returns the annotated affordance list for [observation].
	 *
	 * Steps:
	 * 1. Clear stale conflict hints for trains that are no longer HELD.
	 * 2. Enumerate candidates via [ActionCandidateEnumerator.enumerate].
	 * 3. Validate each candidate via [ActionValidator.validate], store verdict verbatim.
	 * 4. Append [Affordance.NO_OP] as the final entry.
	 */
	fun annotate(observation: DispatcherObservation): List<Affordance> {
		conflictHintLatch?.updateFromObservation(observation)

		val affordances =
			candidates
				.enumerate(observation)
				.map { action -> toAffordance(action, validator.validate(action, observation)) }
				.toMutableList()

		affordances += Affordance.NO_OP
		return affordances
	}

	// ── Private helpers ───────────────────────────────────────────────────────

	/** Maps one (action, verdict) pair to an [Affordance] with no predicate logic. */
	private fun toAffordance(
		action: DispatchAction,
		verdict: ValidationVerdict
	): Affordance {
		val trainId = action.subjectTrainId() ?: Affordance.NO_OP_TRAIN_ID
		val applicable = verdict is ValidationVerdict.Valid
		val baseReason =
			when (verdict) {
				is ValidationVerdict.Valid -> "applicable"
				is ValidationVerdict.Rejected -> "blocked — ${verdict.detail}"
			}
		// Augment rejected request_route reasons with the latched conflict hint (Goal 9 C7 option (a)).
		val reason =
			if (!applicable && action is DispatchAction.RequestRoute) {
				val hint = conflictHintLatch?.getHint(action.trainId)
				if (hint != null) "$baseReason ($hint)" else baseReason
			} else {
				baseReason
			}

		return Affordance(trainId, action.kind, applicable, reason)
	}

	/** Returns the train ID this action targets, or `null` for [DispatchAction.NoOp]. */
	private fun DispatchAction.subjectTrainId(): String? =
		when (this) {
			is DispatchAction.ApproveTrain -> trainId
			is DispatchAction.RequestRoute -> trainId
			is DispatchAction.CancelRoute -> trainId
			is DispatchAction.NoOp -> null
		}
}
