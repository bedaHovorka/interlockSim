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

import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * Failure codes produced by [DispatchDecisionApplier] when an actuator command is refused
 * or produces a non-success result at apply time on the simulation thread.
 *
 * **Distinction from [RejectionCode]:** [RejectionCode] is produced by [ActionValidator] on the
 * driver thread (pre-queue rejection, against the stale snapshot the driver holds).
 * [ApplyFailureCode] is produced by [DispatchDecisionApplier] on the kDisco simulation thread,
 * against the live simulation state at the moment each command is drained from the queue.
 * Pre-queue rejections appear as [ValidationVerdict.Rejected] with a [RejectionCode];
 * apply-time refusals appear as
 * [cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome] subtypes with a non-null
 * [ApplyFailureCode] reason.
 *
 * `ALL_PATHS_BLOCKED` is not an LLM failure: it arises from ordinary network contention at the
 * moment the route-reservation algorithm runs on the sim thread, which [ActionValidator] cannot
 * predict since it never runs pathfinding. It is reported separately from validator rejections
 * and excluded from the invalid-output rate.
 *
 * Each route-refusal code mirrors exactly one `:core` `RouteRequestResult` subtype. All are read-only.
 *
 * ## A legacy view of the typed vocabulary (Issue #1464)
 *
 * Every entry is the commit-stage [DenialCode] of the same name ([denialCode]); the applier produces
 * typed denials and this enum is the schema-13 view of them that `applyFailuresByCode` keeps (#1463 Q6).
 * `CONDITION_FAILED` was deleted in #1464; the run JSON's typed decoders skip that name in older files.
 * A commit code new in #1464 (`ROUTE_SEARCH_INCONCLUSIVE`, `UNRESOLVED_TRAIN`, ...) has no entry here.
 */
enum class ApplyFailureCode {
	/**
	 * All candidate paths to the requested destination were physically occupied at the moment
	 * the route-reservation algorithm ran on the sim thread.
	 *
	 * Maps to `RouteRequestResult.AllPathsBlocked` (`:core`, read-only).
	 *
	 * **Not** an LLM failure — ordinary network contention.  Excluded from the invalid-output
	 * rate.  The agent should retry in a later tick when a path clears.
	 */
	ALL_PATHS_BLOCKED,

	/**
	 * A conflicting reservation or occupancy prevented the requested route from being reserved.
	 *
	 * Maps to `RouteRequestResult.Conflict` (`:core`, read-only).
	 */
	CONFLICT,

	/**
	 * The network topology was searched and holds no path between the requested endpoints.
	 *
	 * Maps to `RouteRequestResult.NoRouteExists` (`:core`, read-only). A refusal that never
	 * reached pathfinding is [UNRESOLVED_ENDPOINT], not this code (Issue #973).
	 */
	NO_ROUTE_EXISTS,

	/**
	 * The interlocking kernel refused before pathfinding because it could not resolve an endpoint
	 * name of the request to an InOut or Semaphore of this network.
	 *
	 * Maps to `RouteRequestResult.UnresolvedEndpoint` (`:core`, read-only).
	 *
	 * **Is** an LLM failure, like [NO_ROUTE_EXISTS]: the identical request fails until the
	 * dispatcher names an endpoint that exists. Not contention, so not counted in
	 * ALL_PATHS_BLOCKED's contention bucket.
	 *
	 * @since Issue #973
	 */
	UNRESOLVED_ENDPOINT,

	/**
	 * The `approve_train` command named a train that is not in the queue: it is admitted already
	 * (a repeated approval), it has left, or the station does not know it. A repeat of the call does not help.
	 * Distinct from [CAP_EXCEEDED_APPLY], which refuses a **queued** train at a full station: the
	 * queue is checked first.
	 *
	 * Emitted since Issue #1923; before it such an approval was reported as applied, so an older run
	 * always counts zero here. The V1 cycle message still does not show it (see
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome.Approved]).
	 *
	 * Stored vocabulary: the name of this entry is a key of `applyFailuresByCode` in the run JSON. Two entries of
	 * this enum were added without a `DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION` bump — DIVERGES_FROM_HELD_ROUTE
	 * (#1066, commit 38adeede4) and APPROVE_REJECTED (#1923) — because typed readers skip unknown keys. The next
	 * stored-vocabulary change on this enum must carry its history line in the "Schema versioning" KDoc
	 * (ruling of 2026-12-31).
	 */
	APPROVE_REJECTED,

	/**
	 * The station concurrent-train capacity was already full when the `approve_train`
	 * command was applied on the simulation thread.
	 *
	 * Can happen even when the pre-queue check passed: [ActionValidator] checks the cap against
	 * a snapshot
	 * ([cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation.activeCount])
	 * taken at the start of the previous tick, so two `approve_train` commands queued in the
	 * same driver cycle can both observe the same pre-tick count and both pass.
	 * [DispatchDecisionApplier] then enforces the cap in FIFO order on the sim thread: the
	 * first is admitted, the second receives this code because the live count now equals the
	 * maximum. The resulting
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome.Approved] surfaces in
	 * the next tick's `applied_outcomes` block so the agent learns the admission did not take
	 * effect. Not to be confused with the pre-queue [RejectionCode.CAPACITY_FULL] code.
	 */
	CAP_EXCEEDED_APPLY,

	/**
	 * The requested route origin was not contiguous with the train's actual position: it bounds
	 * none of the blocks the train holds or occupies, so the train could never reach the route.
	 *
	 * Maps to `RouteRequestResult.OriginNotContiguous` (`:core`).
	 *
	 * **Is** an LLM failure, unlike [ALL_PATHS_BLOCKED]. Contention clears on its own and a retry
	 * eventually succeeds; a wrongly *placed* route never will while the train stays put — the
	 * dispatcher has to ask for a different origin. Counting the two together would hide exactly
	 * the defect this code exists to measure (a correctly directed but wrongly placed route can
	 * reserve the whole line against its own train, leaving no train able to complete a journey).
	 * Fires on the one route-request body of the port, so a zero count is meaningful evidence.
	 */
	ORIGIN_NOT_CONTIGUOUS,

	/**
	 * A command was dropped at apply time because it was structurally invalid in a way that
	 * the driver-thread [ActionValidator] did not (or could not) detect.
	 *
	 * This code is applied defensively for forward-compatibility; a correctly-operating
	 * system should never produce it.  Its appearance in metrics indicates a gap in
	 * [ActionValidator] coverage.
	 *
	 * From Issue #1459 to Issue #1464 it also counted `RouteRequestResult.UnknownTrain` (`:core`). Since
	 * #1464 PR-B that refusal carries its own commit code, `DenialCode.UNRESOLVED_TRAIN` (ruling R2.1), which
	 * is counted only in the typed run JSON keys, so this code no longer counts it.
	 */
	DROPPED_INVALID,

	/**
	 * The request was **permanently** impossible, not merely busy; the impossibility classes are
	 * listed on
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.GeometricallyImpossible].
	 *
	 * Maps to `RouteRequestResult.GeometricallyImpossible` (`:core`, read-only).
	 *
	 * **Is** an LLM failure, unlike [ALL_PATHS_BLOCKED] — same framing as
	 * [ORIGIN_NOT_CONTIGUOUS]. Contention clears on its own and a retry eventually succeeds; a
	 * geometrically impossible route never will while the network topology and signal facings
	 * stay as they are — the dispatcher has to ask for a different route. Counting the two
	 * together would hide exactly the defect this code exists to measure, the same malformation
	 * class [ORIGIN_NOT_CONTIGUOUS] was carved out of [ALL_PATHS_BLOCKED] to fix.
	 *
	 * @since Issue #903
	 */
	GEOMETRICALLY_IMPOSSIBLE,

	/**
	 * Every candidate route was refused because it either does not continue the route the train
	 * already holds or is geometrically impossible, and at least one candidate diverged. The stored
	 * route ends at some target while a divergent candidate would start elsewhere (for example a
	 * train standing at `zA`, holding a route to `doB2`, asking for one that diverges at switch `vA`).
	 *
	 * Maps to `RouteRequestResult.DivergesFromHeldRoute` (`:core`, read-only).
	 *
	 * **Not** [ALL_PATHS_BLOCKED]: no block was busy, so "retry in a later tick" is wrong advice,
	 * and before Issue #1066 this outcome was misreported exactly that way. **Is** an LLM failure,
	 * same framing as [ORIGIN_NOT_CONTIGUOUS] and [GEOMETRICALLY_IMPOSSIBLE]: the identical request
	 * fails until the held route is extended from its target, completed or cancelled
	 * (`cancel_route`), so the dispatcher has to change the request.
	 *
	 * @since Issue #1066
	 */
	DIVERGES_FROM_HELD_ROUTE;

	/** The commit-stage [DenialCode] of the same name (Issue #1464). */
	val denialCode: DenialCode get() = DenialCode.valueOf(name)

	/** @since Issue #1464 */
	companion object {
		private val byDenialCode: Map<DenialCode, ApplyFailureCode> = entries.associateBy { it.denialCode }

		/** The legacy entry of [code], or `null` when [code] has no legacy name (a code new in #1464 included). */
		fun of(code: DenialCode): ApplyFailureCode? = byDenialCode[code]
	}
}
