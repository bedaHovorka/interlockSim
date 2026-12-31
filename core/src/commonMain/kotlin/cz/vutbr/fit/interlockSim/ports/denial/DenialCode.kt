/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports.denial

/**
 * What the identical command can expect after a refusal (#1463 Q1).
 *
 * @since Issue #1464
 */
enum class DenialClass {
	/**
	 * The identical command succeeds later with no change by the dispatcher, *if the blockers proceed*.
	 * WAIT does not promise progress: a head-on pair or a standing blocker can hold it forever, so no
	 * rule may stop a WAIT on its repeat count alone (mutual waits are read from `blockedBy`).
	 */
	WAIT,

	/**
	 * The identical command fails until something the dispatcher controls changes: its origin, its
	 * held route, its batch or its view (a fresh observation).
	 */
	REPLAN,

	/** The identical command fails for the rest of the run; a different request may still succeed. */
	NEVER
}

/**
 * Where a refusal is decided (#1463 Q1).
 *
 * @since Issue #1464
 */
enum class DenialStage {
	/** The validator or tool check, against the snapshot the dispatcher read. */
	PRE_CHECK,

	/** The simulation thread, at the drain that applies the command. */
	COMMIT
}

/**
 * Which [Denial] subtype carries a code; each subtype's `init` checks it.
 *
 * @since Issue #1464
 */
enum class DenialSubtype {
	/** [Denial.Contention]. */
	CONTENTION,

	/** [Denial.Geometric]. */
	GEOMETRIC,

	/** [Denial.Stale]. */
	STALE,

	/** [Denial.PreconditionChanged]. */
	PRECONDITION_CHANGED,

	/** [Denial.Plain]. */
	PLAIN
}

/**
 * The one denial vocabulary of the dispatcher seam (#1463, its 2026-11-27 amendment and the #1464
 * ruling). A code fixes its [denialClass], its [stage] and its [subtype]; none of them depends on the
 * payload. Every former `RejectionCode` and `ApplyFailureCode` name is a code here with the same meaning,
 * except `CONDITION_FAILED`, which is deleted. Codes with no producer yet count zero until their
 * producer lands.
 *
 * `DenialCodeTableTest` pins one row per entry.
 *
 * @property denialClass what the identical command can expect
 * @property stage where the refusal is decided
 * @property subtype the [Denial] subtype that carries this code
 * @since Issue #1464
 */
enum class DenialCode(
	val denialClass: DenialClass,
	val stage: DenialStage,
	val subtype: DenialSubtype
) {
	// ── Commit codes: the former ApplyFailureCode names ────────────────────

	/** The topology was searched and holds no path; it never changes. */
	NO_ROUTE_EXISTS(DenialClass.NEVER, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/** Every candidate is held by other trains or their switch claims. */
	ALL_PATHS_BLOCKED(DenialClass.WAIT, DenialStage.COMMIT, DenialSubtype.CONTENTION),

	/** A block of the route is owned by another train. */
	CONFLICT(DenialClass.WAIT, DenialStage.COMMIT, DenialSubtype.CONTENTION),

	/** The origin bounds none of the blocks the train holds or occupies. */
	ORIGIN_NOT_CONTIGUOUS(DenialClass.REPLAN, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/** The request can never succeed as asked; carries a [GeometricReason]. */
	GEOMETRICALLY_IMPOSSIBLE(DenialClass.NEVER, DenialStage.COMMIT, DenialSubtype.GEOMETRIC),

	/** Every candidate leaves the route the train holds; extend from its target or cancel it. */
	DIVERGES_FROM_HELD_ROUTE(DenialClass.REPLAN, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/** An endpoint name resolved to nothing at commit; the commit twin of [UNKNOWN_ENDPOINT]. */
	UNRESOLVED_ENDPOINT(DenialClass.NEVER, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/** The active-train cap was full at commit; it frees when a train exits. */
	CAP_EXCEEDED_APPLY(DenialClass.WAIT, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/** An approval named a train that is not in the queue: admitted already, unknown, or gone (Issue #1923). */
	APPROVE_REJECTED(DenialClass.NEVER, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/** A structurally invalid command was dropped at commit. */
	DROPPED_INVALID(DenialClass.NEVER, DenialStage.COMMIT, DenialSubtype.PLAIN),

	// ── Commit codes new in #1464 ──────────────────────────────────────────

	/**
	 * The route search stopped at its node budget, so there is no answer about the pair. The answer is
	 * cached per pair, so the identical request is refused the same way.
	 */
	ROUTE_SEARCH_INCONCLUSIVE(DenialClass.NEVER, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/** The command was planned on a snapshot whose precondition no longer holds at commit (#1465). */
	PRECONDITION_CHANGED(DenialClass.REPLAN, DenialStage.COMMIT, DenialSubtype.PRECONDITION_CHANGED),

	/** The batch's snapshot was too old at the drain (raised by #1480). */
	STALE_SNAPSHOT(DenialClass.REPLAN, DenialStage.COMMIT, DenialSubtype.STALE),

	/** A route release was refused; it clears only when the train moves (#1258). */
	RELEASE_REFUSED(DenialClass.WAIT, DenialStage.COMMIT, DenialSubtype.PLAIN),

	/**
	 * The port does not know the train at commit: neither approved nor queued. The commit twin of the
	 * pre-check [UNKNOWN_TRAIN]. NEVER on the dispatcher path; the one exception is the one-tick queue gap
	 * of the synchronous rule-based wiring, which retries every tick and records no denial events.
	 */
	UNRESOLVED_TRAIN(DenialClass.NEVER, DenialStage.COMMIT, DenialSubtype.PLAIN),

	// ── Pre-check codes: the former RejectionCode names ────────────────────

	/** The train is not known to the snapshot. */
	UNKNOWN_TRAIN(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** A required argument was blank. */
	BLANK_ARGUMENT(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** An endpoint name is not in the network. */
	UNKNOWN_ENDPOINT(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** An endpoint named a block, not a signal or an InOut. */
	ENDPOINT_IS_BLOCK_ID(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The train to approve is already active. */
	TRAIN_ALREADY_ACTIVE(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The train has not reached the queue yet. */
	TRAIN_NOT_QUEUED(DenialClass.WAIT, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The active-train cap is full. */
	CAPACITY_FULL(DenialClass.WAIT, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The train has already left the network. */
	TRAIN_ALREADY_EXITED(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The train already holds a route to this target; choose another act. */
	ROUTE_ALREADY_HELD_TO_SAME_TARGET(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The train holds a route to another target; cancel it first. */
	ROUTE_HELD_TO_DIFFERENT_TARGET(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The train is not admitted yet; approve it first. */
	TRAIN_NOT_ADMITTED(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The target is not the train's destination, which is fixed for the run. */
	TARGET_NOT_TRAIN_DESTINATION(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The target is not one of the offered next sections. */
	TARGET_NOT_NEXT_SECTION(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The request spans from the entry to the exit in one route. */
	ROUTE_SPANS_ENTRY_TO_EXIT(DenialClass.NEVER, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** No free path at pre-check; the pre-check twin of [ALL_PATHS_BLOCKED], without candidates. */
	NO_FREE_PATH(DenialClass.WAIT, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The origin is not where the train stands. */
	ORIGIN_NOT_AT_TRAIN_POSITION(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** Nothing to cancel or release: the train holds no route (or no hold). */
	NO_ROUTE_HELD(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The route is released as the train passes; do not cancel it. */
	TRAIN_ON_RESERVED_BLOCK(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** The same action was already given this tick; the first copy stands. */
	DUPLICATE_ACTION_THIS_TICK(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** Too many actions this tick; send it next cycle. */
	ACTION_LIMIT_EXCEEDED(DenialClass.WAIT, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	// ── Pre-check codes new in #1464 (zero count until their producers land) ──

	/** The target does not lead toward the train's own exit (#1461). */
	TARGET_NOT_TOWARD_OWN_EXIT(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** Another exit is held back while the train waits for its own exit (#1461). */
	HOLDING_FOR_OWN_EXIT(DenialClass.WAIT, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** A target without `via` that more than one route-table chain reaches (ADR part 2). */
	AMBIGUOUS_TARGET(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/** A `clear_of` that is not ahead of the train (ADR part 2, P2; #1483). */
	CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/**
	 * A `hold_train` that conflicts with a route of the train itself (ADR part 2, P2; #1483). Cancel the
	 * route first; waiting does not clear it.
	 */
	HOLD_CONFLICTS_WITH_ROUTE(DenialClass.REPLAN, DenialStage.PRE_CHECK, DenialSubtype.PLAIN),

	/**
	 * A route beyond the departure signal of a train that still awaits its planned departure (Issue #1590): the
	 * planned dwell is a state of the train, and no route is set ahead of it before the ready second.
	 */
	TRAIN_DWELLING(DenialClass.WAIT, DenialStage.PRE_CHECK, DenialSubtype.PLAIN)
}
