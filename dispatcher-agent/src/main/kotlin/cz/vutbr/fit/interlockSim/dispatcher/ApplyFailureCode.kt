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
 * Each route-refusal code mirrors exactly one `:core` `RouteRequestResult` subtype, except that
 * `RouteRequestResult.UnknownTrain` (Issue #1459) is counted under [DROPPED_INVALID]. All are
 * read-only.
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
	 * The `approve_train` command was applied but the admission callback rejected the train
	 * (e.g. the train was already active, had already exited, or was otherwise invalid).
	 * Distinct from [CAP_EXCEEDED_APPLY], which fires when the capacity ceiling is hit before
	 * the callback is invoked.
	 *
	 * **Not currently emitted in production** — `applyApproveTrain` only ever refuses with
	 * [CAP_EXCEEDED_APPLY]; surfacing a richer refusal reason here requires a wider
	 * `onApproveTrain` callback-signature change (the callback is `(String) -> Unit`, kept
	 * that way for backward compatibility — see the [DispatchDecisionApplier] constructor
	 * KDoc). The [ActionOutcomeAggregator] pre-populates it with a zero count so it stays
	 * present in summaries.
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
	 * Fires on both the facade and legacy actuator paths, so a zero count is meaningful evidence.
	 */
	ORIGIN_NOT_CONTIGUOUS,

	/**
	 * One of the four ESA-11 route conditions refused the route (the four-condition
	 * [cz.vutbr.fit.interlockSim.sim.InterlockingFacade.requestRoute] path), distinct from
	 * [ORIGIN_NOT_CONTIGUOUS] (a non-contiguous origin is reported as its own code on both the
	 * facade and legacy paths).
	 *
	 * Maps to `RouteRequestResult.ConditionFailed` (`:core`, read-only), which carries a
	 * `retryable` flag: `true` is transient contention (a block occupied/switch locked by another
	 * train — semantically akin to [ALL_PATHS_BLOCKED]/[CONFLICT]); `false` is a permanent
	 * dispatcher output defect (empty route, mismatched entry signal, unknown name, un-clearable
	 * signal — semantically akin to [NO_ROUTE_EXISTS]/[ORIGIN_NOT_CONTIGUOUS]). The single enum
	 * value cannot itself split the two; the flag on the result and the rendered `reason` prose
	 * do.
	 *
	 * **Not currently emitted in production** — production `request_route` tool calls go through
	 * the one body of `DefaultNetworkActuatorPort.requestRoute` (Issue #1459), which never
	 * produces a four-condition `ConditionFailed` (it sets [NO_ROUTE_EXISTS]/[ALL_PATHS_BLOCKED]/
	 * [CONFLICT]/[ORIGIN_NOT_CONTIGUOUS] instead). This code exists so the exhaustive
	 * `RouteRequestResult` → `ApplyFailureCode` mapping in [DispatchDecisionApplier] stays total
	 * and a future caller of the four-condition path does not silently drop its refusals. The
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeAggregator] pre-populates it with a
	 * zero count so it stays present in summaries.
	 *
	 * @since Issue #834 (SP2c.11 — Goal 10, review finding #2)
	 */
	CONDITION_FAILED,

	/**
	 * A command was dropped at apply time because it was structurally invalid in a way that
	 * the driver-thread [ActionValidator] did not (or could not) detect.
	 *
	 * This code is applied defensively for forward-compatibility; a correctly-operating
	 * system should never produce it.  Its appearance in metrics indicates a gap in
	 * [ActionValidator] coverage.
	 *
	 * Since Issue #1459 it also counts `RouteRequestResult.UnknownTrain` (`:core`): the port refused a
	 * route for a train that is neither approved nor queued, a command the validator's
	 * [RejectionCode.UNKNOWN_TRAIN] should have stopped. That result has no entry of its own here,
	 * because a new entry would change the zero-filled key set of the run JSON.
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
	DIVERGES_FROM_HELD_ROUTE
}
