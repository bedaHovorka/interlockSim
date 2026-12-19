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
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * Rejection codes produced by [ActionValidator] when a [DispatchAction] fails pre-execution
 * validation.
 *
 * Codes are grouped by the action type they guard and by their semantic category.
 *
 * ## Reading the groups
 *
 * - **Shape / identity** — argument-level guards applicable to any action with a `trainId` or
 *   endpoint-name argument.
 * - **approve_train** — guards specific to [DispatchAction.ApproveTrain].
 * - **request_route** — guards specific to [DispatchAction.RequestRoute].
 * - **cancel_route** — guards specific to [DispatchAction.CancelRoute].
 * - **meta** — batch-level limits managed by [ActionValidator.validateBatch].
 *
 * ## A legacy view of the typed vocabulary (Issue #1464)
 *
 * Every entry is the pre-check [DenialCode] of the same name ([denialCode]); this enum is the schema-13 view
 * that `rejectionsByCode` keeps (#1463 Q6). A pre-check code new in #1464 has no entry here. One later code has one:
 * [TRAIN_DWELLING] (Issue #1590, traffic-simulation-expert ruling, schema 25).
 */
enum class RejectionCode {
	// ── Shape / identity ─────────────────────────────────────────────────────

	/** `trainId` was not found in the current [cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation]. */
	UNKNOWN_TRAIN,

	/** A required string argument was blank (empty or whitespace-only). */
	BLANK_ARGUMENT,

	/**
	 * `fromEndpointName` or `toEndpointName` was not found in the set of valid InOut / Signal
	 * names for this network.
	 */
	UNKNOWN_ENDPOINT,

	/**
	 * `fromEndpointName` or `toEndpointName` is a block ID (from the block-ID set) rather than
	 * an InOut or Signal name. Block IDs are never valid route endpoints.
	 */
	ENDPOINT_IS_BLOCK_ID,

	// ── approve_train ─────────────────────────────────────────────────────────

	/**
	 * The train is already approved and active in the simulation (phase is
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.TrainPhase.RUNNING],
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.TrainPhase.DWELLING], or
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.TrainPhase.HELD]).
	 */
	TRAIN_ALREADY_ACTIVE,

	/**
	 * The train is known but is not currently waiting in the admission queue
	 * ([cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation.queued]).
	 */
	TRAIN_NOT_QUEUED,

	/** The station is at full concurrent-train capacity; no room to admit another train. */
	CAPACITY_FULL,

	/**
	 * The train has already exited the network (phase is
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.TrainPhase.EXITED]).
	 */
	TRAIN_ALREADY_EXITED,

	// ── request_route ─────────────────────────────────────────────────────────

	/**
	 * The train already holds a path reservation whose target equals the requested
	 * `toEndpointName` — re-requesting the same route is a no-op that should not reach the
	 * interlocking. This is the machine-readable defence against redundant same-target requests.
	 *
	 * The outer [ActionValidator] gate fires **before** any post to a decision hand-off, and
	 * before [cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService] is
	 * reached, so the redundant request never becomes a
	 * [cz.vutbr.fit.interlockSim.command.HighLevelCommand], never enters the queue, and never
	 * reaches `reservePath`.
	 */
	ROUTE_ALREADY_HELD_TO_SAME_TARGET,

	/**
	 * The train holds a reservation toward a *different* target. The dispatcher must cancel
	 * that route with [DispatchAction.CancelRoute] before requesting a new one.
	 */
	ROUTE_HELD_TO_DIFFERENT_TARGET,

	/**
	 * The train has not been admitted to the simulation yet (phase is
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.TrainPhase.QUEUED]); requesting a
	 * route for a queued train is premature.
	 */
	TRAIN_NOT_ADMITTED,

	/**
	 * `toEndpointName` does not match the train's declared destination
	 * ([cz.vutbr.fit.interlockSim.dispatcher.observation.TrainView.destinationInOutName]).
	 *
	 * **Domain open point (railway-civil-engineer ruling pending):** this rejection may be
	 * too strict for shunting and reversal scenarios where an intermediate endpoint serves as
	 * a temporary target. The first-cut implementation treats it as a hard rejection; a future
	 * ruling may demote it to a warning surfaced in the affordance line instead.
	 */
	TARGET_NOT_TRAIN_DESTINATION,

	/**
	 * A section-hop (Signal) `toEndpointName` is not one of the separators the interlocking lists
	 * one section ahead of `fromEndpointName` for this train (Issue #1378) — it is behind the train,
	 * sideways, or more than one section away. The Signal-target counterpart of
	 * [TARGET_NOT_TRAIN_DESTINATION], which covers InOut targets only.
	 *
	 * The Praha stall it closes is told once, in full, in [NextSectionTargets]'s KDoc.
	 *
	 * Decided by the shared pure rule [NextSectionTargets] over
	 * [cz.vutbr.fit.interlockSim.sim.BlockInputObservation.candidateTargets] — the list the prompt's
	 * NEXT SECTION line is rendered from. A listed but unavailable target passes (the engine answers
	 * it), and the rule is inert when no input of the train facing `fromEndpointName` carries a
	 * candidate list, so look-ahead requests — and a train whose path already extends beyond the
	 * signal without awaiting a route extension — are never refused by it.
	 */
	TARGET_NOT_NEXT_SECTION,

	/**
	 * Both `fromEndpointName` and `toEndpointName` are InOuts, so the route would span the station
	 * from entry to exit and hold every block in between (Issue #936).
	 *
	 * ## Why this is a hard rejection rather than a preference
	 *
	 * A granted full-span route installs a `PathInfo` covering the whole station. The Step 0a
	 * fail-safe in
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry] then refuses to merge
	 * any later hop-wise route into it — a hop starts at an intermediate signal, never at the
	 * frozen path's end — so the stale path survives for the rest of the run. The train's
	 * reservation count never drains (its journey is never credited) and every block the full-span
	 * grant reserved but the train does not traverse stays RESERVED, unavailable to every other
	 * train. Measured across the `shuntingLoopAI` runs of Issue #936 this cost 3-4 of 5 journeys
	 * per run.
	 *
	 * This is also the ESA-11 reading: a route is set between adjacent main signals. An entry route
	 * starts at the entry point and an exit route ends at the exit point, but no single route runs
	 * entry-to-exit.
	 *
	 * Distinct from [TARGET_NOT_TRAIN_DESTINATION], which fires when the target is the *wrong*
	 * InOut. This one fires even when the target is the train's declared destination — being
	 * correctly directed does not make a full-span reservation safe.
	 */
	ROUTE_SPANS_ENTRY_TO_EXIT,

	/**
	 * Every track block visible in the current observation is already owned (reserved or
	 * occupied) by another train; no path to any endpoint is plausibly free.
	 *
	 * ## Stated limitation
	 *
	 * True path-freedom requires running the reservation algorithm, which is impure and
	 * sim-thread-bound. [ActionValidator] **must not** run pathfinding. This code is therefore
	 * decided from observation-visible ownership only: it fires when *all* blocks in
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation.blocks] are
	 * non-FREE (owned by other trains). That is sound — if no block is free there is definitely
	 * no free path — but incomplete: requests that pass this check may still fail inside
	 * `reservePath` and surface as `ALL_PATHS_BLOCKED` applied-outcomes next tick (SP2c.17).
	 *
	 * Do not present this validator as complete. The `:core` guard is retained as defence-in-depth.
	 */
	NO_FREE_PATH,

	/**
	 * The `fromEndpointName` does not correspond to the train's current position.
	 *
	 * The legal origins come from [cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.legalOriginsOf],
	 * the one rule `RequestRouteTool` and [ActionValidator] share (Issue #1414): a train standing at
	 * a signal starts there; an approved train that has not entered starts at its timetable entry or
	 * at the signal its entry route reaches; a queued train starts at an InOut.
	 *
	 * ## Stated limitation
	 *
	 * A moving train gets no origin check: its signal ahead changes under the dispatcher's feet, so
	 * requiring a match there would reject legitimate look-ahead requests. The `:core` interlocking
	 * layer rejects routes whose origin does not connect to the train's footprint regardless.
	 */
	ORIGIN_NOT_AT_TRAIN_POSITION,

	/**
	 * The train still awaits its planned departure (Issue #1590): a route beyond its departure signal is refused
	 * until the ready second, max(planned departure, stand + minimum dwell). The planned dwell is a state of the
	 * train, not a dispatcher command; a proceed aspect does not shorten it. Decided by
	 * [cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.admits] over
	 * [cz.vutbr.fit.interlockSim.sim.BlockInputObservation.ownerAwaitsPlannedDeparture].
	 */
	TRAIN_DWELLING,

	// ── cancel_route ─────────────────────────────────────────────────────────

	/** The train holds no path reservation; there is nothing to cancel. */
	NO_ROUTE_HELD,

	/**
	 * The train is physically occupying its front block
	 * ([cz.vutbr.fit.interlockSim.dispatcher.observation.BlockView.state] is OCCUPIED) and that
	 * block is part of its reservation. Releasing a route while the train is on a reserved block
	 * is unsafe.
	 *
	 * **Stated limitation:** the observation exposes only the train's front section, so this
	 * check covers the front block only — it cannot detect a train occupying a non-front
	 * reserved block (a rare mid-transit case). The `:core` interlocking layer remains the
	 * authoritative guard for full reservation integrity.
	 */
	TRAIN_ON_RESERVED_BLOCK,

	// ── Meta (batch-level) ────────────────────────────────────────────────────

	/**
	 * The same action value appeared more than once in the current [ActionValidator.validateBatch]
	 * call. Duplicate actions are structurally identical (same action type and same field values).
	 */
	DUPLICATE_ACTION_THIS_TICK,

	/**
	 * The batch already contains [ActionValidator.maxActionsPerTick] valid (non-[DispatchAction.NoOp])
	 * actions; this action would exceed the per-tick limit.
	 */
	ACTION_LIMIT_EXCEEDED;

	/** The pre-check [DenialCode] of the same name (Issue #1464). */
	val denialCode: DenialCode get() = DenialCode.valueOf(name)

	/** @since Issue #1464 */
	companion object {
		private val byDenialCode: Map<DenialCode, RejectionCode> = entries.associateBy { it.denialCode }

		/** The legacy entry of [code], or `null` when [code] has no legacy name (a code new in #1464 included). */
		fun of(code: DenialCode): RejectionCode? = byDenialCode[code]
	}
}
