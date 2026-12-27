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

import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation
import cz.vutbr.fit.interlockSim.dispatcher.observation.QueuedTrainView
import cz.vutbr.fit.interlockSim.dispatcher.observation.TrainPhase
import cz.vutbr.fit.interlockSim.dispatcher.observation.TrainView
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.LegalOrigins

/**
 * Pure, pre-execution validator for [DispatchAction] values (SP2c.3, Issue #826).
 *
 * **Non-production reference implementation (Issue #990).** This validator has no production
 * construction site; the production LLM loop is [AgentLoopDriver], wired in
 * `desktop-ui/.../ExampleRegistry.kt` `wireDispatcherAgent`, which enforces route legality via
 * `RequestRouteTool`'s tool-local [RejectionCode] checks and
 * [DispatchDecisionApplier][cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier]'s
 * `ApplyFailureCode` checks at apply time, not via this class. This class is exercised by its own
 * unit test suite. It was the legality table of the Goal 10 reference loop (`DispatchTickLoop`), which
 * Issue #1620 removed together with the P10 gate runner and the paused-clock harnesses that drove it. No test
 * executes
 * this table against the production layers named above; `RejectionCodeExhaustivenessTest` locks
 * only 1:1 enum-name coverage between [RejectionCode] and this class, so parity between the
 * tool-local and apply-time checks is not guaranteed by this class's existence.
 *
 * ## Guarantees
 *
 * - **Pure**: [validate] and [validateBatch] never mutate any field of this instance or any
 *   of their arguments. Calling [validate] 1 000× on the same inputs always returns
 *   structurally equal [ValidationVerdict] values.
 * - **No simulation state**: this class holds no reference to
 *   [cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort], a decision hand-off, or any
 *   other live simulation object. All information comes from the constructor-supplied static
 *   sets and the [DispatcherObservation] passed at call time.
 *
 * ## Defence-in-depth contract
 *
 * [ActionValidator] is the **outer** gate, designed to run on the agent driver thread before any
 * [DecisionPoster.postAll] call; at the close of Goal 9B no production source set constructs it (see the header
 * note), so this contract lives at the design level and in the test wirings.
 * The [cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService]
 * guard that was added in commit `e1e4b660` is the **inner** gate: it runs on the kDisco
 * simulation thread when `reservePath` is actually applied. Both gates check the same
 * reservation-conflict predicate for [DispatchAction.RequestRoute] (specifically
 * [RejectionCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET]). The outer gate produces a
 * machine-readable [RejectionCode] that the model can read next tick; the inner gate is
 * defence-in-depth (C10) and cannot produce a channel back to the agent.
 *
 * ## Limitation of [RejectionCode.NO_FREE_PATH]
 *
 * True path-freedom requires the reservation algorithm, which is impure and sim-thread-bound.
 * This validator must **not** run pathfinding. [RejectionCode.NO_FREE_PATH] is therefore
 * decided from observation-visible ownership only — it fires when all blocks in the observation
 * are non-FREE. That is sound but incomplete: requests passing this check may still fail inside
 * `reservePath`. Do not present this validator as a complete path-feasibility oracle; the `:core`
 * guard is retained as defence-in-depth for exactly this reason.
 *
 * ## Limitation of [RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION]
 *
 * The origin rule is [RouteRequestAdmission.legalOriginsOf], shared with `RequestRouteTool`
 * (Issue #1414): a train standing at a signal must start there, and an approved train that has not
 * entered yet must start at its timetable entry or at the signal its entry route reaches. A moving
 * train gets no origin check: its signal ahead changes under the dispatcher's feet and a look-ahead
 * extension starts at the held route's end. The `:core` interlocking layer rejects routes whose
 * origin does not connect to the train's footprint regardless.
 *
 * @param validEndpointNames Exact set of InOut and Signal names this network recognises.
 *   Captured once at agent construction — topology is static and never changes during a run.
 * @param blockIds Exact set of block IDs. Used to detect
 *   [RejectionCode.ENDPOINT_IS_BLOCK_ID] before the endpoint-existence check.
 * @param inOutNames The InOut subset of [validEndpointNames], used to detect
 *   [RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT]. Defaults to empty, which disables that check.
 *
 *   **This validator has no production construction site** — the live rejection of full-span routes
 *   happens in
 *   [cz.vutbr.fit.interlockSim.dispatcher.agents.tools.RequestRouteTool.execute], which is on the
 *   agent's actual tool path. The rule is mirrored here so the two layers cannot disagree if this
 *   validator is ever wired up; anyone doing that wiring must pass `inOutNames`, or the check ships
 *   silently disabled.
 * @param maxActionsPerTick Maximum number of non-[DispatchAction.NoOp] valid actions allowed
 *   in one [validateBatch] call. Defaults to `3`.
 * @param routeTable The frozen route table of the network (Issue #1471), read only for a queued
 *   train's first offered entry route ([RouteTable.firstOfferedEntryRoute], Issue #1415). It has no
 *   default (Issue #1588): [RouteTable.EMPTY] offers none, so with it a route from the train's entry InOut stays
 *   [RejectionCode.TRAIN_NOT_ADMITTED] (fail closed); a route from any other origin is refused
 *   [RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION] whatever the table holds (when `inOutNames` is set).
 *
 * @since Issue #826 (SP2c.3 — Goal 10)
 */
class ActionValidator(
	private val validEndpointNames: Set<String>,
	private val blockIds: Set<String>,
	private val maxActionsPerTick: Int = DEFAULT_MAX_ACTIONS_PER_TICK,
	private val inOutNames: Set<String> = emptySet(),
	private val routeTable: RouteTable
) {
	companion object {
		/** Default per-tick action limit used when [maxActionsPerTick] is not specified. */
		const val DEFAULT_MAX_ACTIONS_PER_TICK: Int = 3
	}

	/**
	 * Validates a single [DispatchAction] against the given [observation].
	 *
	 * Returns [ValidationVerdict.Valid] when the action passes all checks, or
	 * [ValidationVerdict.Rejected] with a [RejectionCode] and human-readable detail message
	 * when any check fails. Never mutates [action] or [observation].
	 *
	 * Note: batch-level codes ([RejectionCode.DUPLICATE_ACTION_THIS_TICK],
	 * [RejectionCode.ACTION_LIMIT_EXCEEDED]) are never produced by this method — use
	 * [validateBatch] to apply those checks.
	 */
	fun validate(
		action: DispatchAction,
		observation: DispatcherObservation
	): ValidationVerdict =
		when (action) {
			is DispatchAction.ApproveTrain -> validateApproveTrain(action, observation)
			is DispatchAction.RequestRoute -> validateRequestRoute(action, observation)
			is DispatchAction.CancelRoute -> validateCancelRoute(action, observation)
			is DispatchAction.NoOp -> ValidationVerdict.Valid
		}

	/**
	 * Validates a batch of [actions] in order, applying individual validation plus batch-level
	 * duplicate and action-count limits.
	 *
	 * ## Batch-level checks
	 *
	 * After each action passes individual validation, two additional batch checks are applied:
	 *
	 * - **[RejectionCode.DUPLICATE_ACTION_THIS_TICK]**: a structurally equal action has already
	 *   appeared in this batch (tracked by value equality). [DispatchAction.NoOp] is exempt from
	 *   duplicate tracking — multiple NoOps are silently accepted.
	 * - **[RejectionCode.ACTION_LIMIT_EXCEEDED]**: the running count of valid non-NoOp actions
	 *   has reached [maxActionsPerTick]; this action would exceed the limit.
	 *
	 * Duplicate tracking applies to ALL action types (valid or individually rejected) except
	 * [DispatchAction.NoOp]. The action-count limit applies only to individually-valid non-NoOp
	 * actions.
	 *
	 * ## Former loop caller (SP2c.5; removed by Issue #1620)
	 *
	 * The reference loop (`DispatchTickLoop`) did NOT call this
	 * batch method: it validated each emitted action one at a time via [validate] and enforced the
	 * per-tick cap with `take(maxActionsPerTick)` on the emission list. The optimistic intra-tick
	 * projection (`applyOptimistically`) fed each action's post-state into the next [validate]
	 * call, so within-tick duplicates were caught by the single-action conflict rule rather than by
	 * [RejectionCode.DUPLICATE_ACTION_THIS_TICK]. This batch method is therefore exercised by tests
	 * and by any future caller that validates a pre-built action list in one shot; it is kept in sync
	 * with [validate] so the two paths cannot drift.
	 *
	 * @return One [Pair] per input action, in the same order, pairing each action with its
	 *   [ValidationVerdict].
	 */
	fun validateBatch(
		actions: List<DispatchAction>,
		observation: DispatcherObservation
	): List<Pair<DispatchAction, ValidationVerdict>> {
		val seenActions = mutableSetOf<DispatchAction>()
		var validCount = 0

		return actions.map { action ->
			val verdict =
				when {
					action is DispatchAction.NoOp -> {
						ValidationVerdict.Valid
					}

					action in seenActions -> {
						ValidationVerdict.Rejected(
							RejectionCode.DUPLICATE_ACTION_THIS_TICK,
							"Duplicate action in this tick: ${action.kind}"
						)
					}

					else -> {
						seenActions.add(action)
						val individual = validate(action, observation)
						if (individual is ValidationVerdict.Valid) {
							if (validCount >= maxActionsPerTick) {
								ValidationVerdict.Rejected(
									RejectionCode.ACTION_LIMIT_EXCEEDED,
									"Per-tick action limit ($maxActionsPerTick) exceeded; drop non-essential actions"
								)
							} else {
								validCount++
								ValidationVerdict.Valid
							}
						} else {
							individual
						}
					}
				}
			action to verdict
		}
	}

	// ── Private helpers ───────────────────────────────────────────────────────

	private fun validateApproveTrain(
		action: DispatchAction.ApproveTrain,
		observation: DispatcherObservation
	): ValidationVerdict {
		if (action.trainId.isBlank()) {
			return rejected(RejectionCode.BLANK_ARGUMENT, "trainId must not be blank")
		}

		val trainInList = observation.trains.find { it.trainId == action.trainId }
		val trainInQueue = observation.queued.find { it.trainId == action.trainId }

		if (trainInList == null && trainInQueue == null) {
			return rejected(RejectionCode.UNKNOWN_TRAIN, "Unknown train '${action.trainId}'")
		}

		if (trainInList != null && trainInList.phase == TrainPhase.EXITED) {
			return rejected(
				RejectionCode.TRAIN_ALREADY_EXITED,
				"Train '${action.trainId}' has already exited the network"
			)
		}

		if (trainInList != null &&
			trainInList.phase in setOf(TrainPhase.RUNNING, TrainPhase.DWELLING, TrainPhase.HELD)
		) {
			return rejected(
				RejectionCode.TRAIN_ALREADY_ACTIVE,
				"Train '${action.trainId}' is already active (phase: ${trainInList.phase})"
			)
		}

		if (trainInQueue == null) {
			return rejected(
				RejectionCode.TRAIN_NOT_QUEUED,
				"Train '${action.trainId}' is not in the admission queue"
			)
		}

		if (observation.activeCount >= observation.capacity) {
			return rejected(
				RejectionCode.CAPACITY_FULL,
				"Station at capacity: ${observation.activeCount} of ${observation.capacity} active trains"
			)
		}

		return ValidationVerdict.Valid
	}

	private fun validateRequestRoute(
		action: DispatchAction.RequestRoute,
		observation: DispatcherObservation
	): ValidationVerdict {
		validateRequestRouteArguments(action)?.let { return it }

		val trainInList = observation.trains.find { it.trainId == action.trainId }
		val trainInQueue = observation.queued.find { it.trainId == action.trainId }

		validateRequestRouteTrainPhase(action, trainInList, trainInQueue)?.let { return it }
		validateRequestRouteConflict(action, observation)?.let { return it }
		validateRequestRouteDestinationAndOrigin(action, trainInList)?.let { return it }
		validateRequestRouteNextSection(action, observation)?.let { return it }
		validateRequestRoutePathAvailability(action, observation)?.let { return it }
		validateRequestRouteSpan(action)?.let { return it }

		return ValidationVerdict.Valid
	}

	// ── validateRequestRoute helpers (split out to keep cyclomatic complexity under threshold) ──

	private fun validateRequestRouteArguments(action: DispatchAction.RequestRoute): ValidationVerdict.Rejected? {
		if (action.trainId.isBlank() || action.fromEndpointName.isBlank() || action.toEndpointName.isBlank()) {
			return rejected(
				RejectionCode.BLANK_ARGUMENT,
				"All three arguments (trainId, fromEndpointName, toEndpointName) must be non-blank"
			)
		}

		if (action.fromEndpointName in blockIds || action.toEndpointName in blockIds) {
			val offender =
				if (action.fromEndpointName in blockIds) action.fromEndpointName else action.toEndpointName
			return rejected(
				RejectionCode.ENDPOINT_IS_BLOCK_ID,
				"'$offender' is a block ID, not an InOut or Signal name — " +
					"valid endpoint names: ${validEndpointNames.sorted().joinToString(", ")}"
			)
		}

		if (action.fromEndpointName !in validEndpointNames || action.toEndpointName !in validEndpointNames) {
			val offender =
				if (action.fromEndpointName !in validEndpointNames) action.fromEndpointName else action.toEndpointName
			return rejected(
				RejectionCode.UNKNOWN_ENDPOINT,
				"Unknown endpoint '$offender' — valid names: ${validEndpointNames.sorted().joinToString(", ")}"
			)
		}

		return null
	}

	private fun validateRequestRouteTrainPhase(
		action: DispatchAction.RequestRoute,
		trainInList: TrainView?,
		trainInQueue: QueuedTrainView?
	): ValidationVerdict.Rejected? {
		if (trainInList == null && trainInQueue == null) {
			return rejected(RejectionCode.UNKNOWN_TRAIN, "Unknown train '${action.trainId}'")
		}

		if (trainInList != null && trainInList.phase == TrainPhase.EXITED) {
			return rejected(
				RejectionCode.TRAIN_ALREADY_EXITED,
				"Train '${action.trainId}' has already exited; cannot request a route"
			)
		}

		val queuedPhase =
			(trainInList != null && trainInList.phase == TrainPhase.QUEUED) ||
				(trainInQueue != null && trainInList == null)
		if (queuedPhase && trainInQueue != null) {
			when (val answer = validateQueuedTrainEntryRoute(action, trainInQueue)) {
				is QueuedEntryAnswer.Refused -> return answer.verdict
				QueuedEntryAnswer.AdmitEntryRoute -> return null
				QueuedEntryAnswer.NotApplicable -> Unit
			}
		}
		if (queuedPhase) {
			return rejected(
				RejectionCode.TRAIN_NOT_ADMITTED,
				"Train '${action.trainId}' has not been admitted yet (still queued)"
			)
		}

		return null
	}

	/** The answer of [validateQueuedTrainEntryRoute]. */
	private sealed interface QueuedEntryAnswer {
		/** The origin is not the entry InOut: refused with [verdict]. */
		class Refused(
			val verdict: ValidationVerdict.Rejected
		) : QueuedEntryAnswer

		/** The first offered entry route itself: admitted, the remaining checks apply. */
		data object AdmitEntryRoute : QueuedEntryAnswer

		/** Any other case: the caller keeps [RejectionCode.TRAIN_NOT_ADMITTED]. */
		data object NotApplicable : QueuedEntryAnswer
	}

	/**
	 * The origin rule for a train still in the admission queue (Issue #1415):
	 * [RouteRequestAdmission.legalOriginsOf] over its entry InOut ([QueuedTrainView.entryInOutName]).
	 *
	 * - An origin other than the entry is refused [RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION]; the
	 *   denial's alternatives carry the entry, and the text names the first offered route from it when
	 *   the [routeTable] has one ([RouteTable.firstOfferedEntryRoute]).
	 * - The first offered entry route itself (from the entry to that route's target) is admitted
	 *   ([QueuedEntryAnswer.AdmitEntryRoute]): the remaining checks apply.
	 * - Answers [QueuedEntryAnswer.NotApplicable] (the caller keeps [RejectionCode.TRAIN_NOT_ADMITTED])
	 *   for any other target, when
	 *   the table offers no route (fail closed), and when [inOutNames] is empty (the rule is inert).
	 */
	private fun validateQueuedTrainEntryRoute(
		action: DispatchAction.RequestRoute,
		queued: QueuedTrainView
	): QueuedEntryAnswer {
		val facts =
			RouteRequestAdmission.OriginFacts(
				queuedEntryInOutName = queued.entryInOutName,
				isActive = false,
				frontSectionName = null,
				timetableOriginName = null,
				signalAheadName = null,
				velocity = 0.0
			)
		val rule = RouteRequestAdmission.legalOriginsOf(facts, inOutNames) ?: return QueuedEntryAnswer.NotApplicable
		val firstOffered = routeTable.firstOfferedEntryRoute(queued.entryInOutName)
		if (!rule.accepts(action.fromEndpointName)) {
			val entry = rule.names.singleOrNull()
			val entryRoute = firstOffered?.let { " with toEndpointName '${it.toName}' (its first offered route)" }.orEmpty()
			val detail =
				if (entry == null) {
					"Train '${action.trainId}' has not entered the network yet and its entry InOut is unknown; " +
						"no route can start at '${action.fromEndpointName}'"
				} else {
					"Train '${action.trainId}' has not entered the network yet; it waits at '$entry'. " +
						"fromEndpointName must be '$entry'$entryRoute, got '${action.fromEndpointName}'"
				}
			return QueuedEntryAnswer.Refused(
				ValidationVerdict.Rejected(
					Denial.Plain(
						code = RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION.denialCode,
						detail = detail,
						alternatives = rule.names.toList()
					)
				)
			)
		}
		return if (firstOffered != null && action.toEndpointName == firstOffered.toName) {
			QueuedEntryAnswer.AdmitEntryRoute
		} else {
			QueuedEntryAnswer.NotApplicable
		}
	}

	private fun validateRequestRouteConflict(
		action: DispatchAction.RequestRoute,
		observation: DispatcherObservation
	): ValidationVerdict.Rejected? {
		val existingReservation =
			observation.reservations.find { it.trainId == action.trainId } ?: return null

		// Forward extension: train holds a route to X, and the new request starts from X — this is
		// the normal multi-hop case where the dispatcher extends the path one section at a time.
		//
		// Two INDEPENDENT preflight layers guard this shape (Issue #834, Issue #1066):
		// 1. This validator refuses a non-continuing request before it reaches the kernel.
		// 2. The kernel itself now refuses it too: DefaultPathReservationService screens a
		//    divergent candidate at Step 1.6, BEFORE any block, switch or signal is touched, and
		//    reports a distinct DivergesFromHeldRoute instead of leaving an orphaned tail for
		//    OrphanReservationSweeper to reclaim. (Before Issue #1066 the kernel did leave such a
		//    tail, which is what made this validator the only pre-commit gate.)
		// Both layers must stay: the validator gives the model an immediate, actionable rejection
		// from observation data alone, while the kernel gate protects every caller that bypasses
		// the validator (tests, sim entry paths). Do not delete either as redundant with the other.
		if (action.fromEndpointName == existingReservation.targetName) {
			return null
		}

		return if (existingReservation.targetName == action.toEndpointName) {
			rejected(
				RejectionCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET,
				"Train '${action.trainId}' already holds a route to '${action.toEndpointName}' " +
					"(blocks: ${existingReservation.blockIds.joinToString(",")})"
			)
		} else {
			rejected(
				RejectionCode.ROUTE_HELD_TO_DIFFERENT_TARGET,
				"Train '${action.trainId}' holds a route to '${existingReservation.targetName}'; " +
					"issue cancel_route first before requesting a new route to '${action.toEndpointName}'"
			)
		}
	}

	private fun validateRequestRouteDestinationAndOrigin(
		action: DispatchAction.RequestRoute,
		trainInList: TrainView?
	): ValidationVerdict.Rejected? {
		// Section-scoped requests (Issue #848 / #829) target an intermediate hop, not the train's
		// final destination — the `request_route` tool's Signal-target requests, and before Issue #1620 the
		// per-block-boundary ReservePath mapping of `RuleBasedEmissionStrategy`. Only EndToEnd requests are
		// checked against the declared destination.
		if (action.scope == RouteScope.EndToEnd &&
			trainInList != null &&
			action.toEndpointName != trainInList.destinationInOutName
		) {
			return rejected(
				RejectionCode.TARGET_NOT_TRAIN_DESTINATION,
				"'${action.toEndpointName}' is not the declared destination of train '${action.trainId}' " +
					"(declared: '${trainInList.destinationInOutName}'). " +
					"Note: domain ruling pending — this may be relaxed for shunting/reversal scenarios."
			)
		}

		if (trainInList != null) validateRequestRouteOrigin(action, trainInList)?.let { return it }

		return null
	}

	/**
	 * The origin rule shared with `RequestRouteTool`: [RouteRequestAdmission.legalOriginsOf] over the
	 * same facts the tool reads from the snapshot, here from the train's [TrainView] (Issue #1414).
	 * A queued train given its first offered entry route does reach this check (with `isActive = true`
	 * hardcoded below); that is harmless today because a queued [TrainView] has a null origin, front
	 * and signal, so the rule is null. Otherwise the rule is one of the two active cases or none (a
	 * moving train).
	 */
	private fun validateRequestRouteOrigin(
		action: DispatchAction.RequestRoute,
		train: TrainView
	): ValidationVerdict.Rejected? {
		val facts =
			RouteRequestAdmission.OriginFacts(
				queuedEntryInOutName = null,
				isActive = true,
				frontSectionName = train.frontSectionName,
				timetableOriginName = train.originInOutName,
				signalAheadName = train.signalAheadName,
				velocity = train.velocityMps
			)
		val rule = RouteRequestAdmission.legalOriginsOf(facts, inOutNames) ?: return null
		if (rule.accepts(action.fromEndpointName)) return null
		val where =
			when (rule) {
				is LegalOrigins.AtSignal -> "is standing at signal '${rule.signal}'"

				is LegalOrigins.AtEntry -> "is approved but has not entered the network yet (it enters at '${rule.entryInOut}')"

				// Exhausts the sealed interface; unreachable for this caller: with no queued entry
				// passed above, the rule can never be AtInOut (the rule returns it
				// for a non-active train only).
				is LegalOrigins.AtInOut -> "has not entered the network yet"
			}
		return rejected(
			RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION,
			"Train '${action.trainId}' $where; fromEndpointName must be " +
				rule.names.joinToString(" or ") { "'$it'" } + ", got '${action.fromEndpointName}'"
		)
	}

	/**
	 * Rejects a section-hop (Signal) target that is not listed one section ahead of the origin for
	 * this train, or (Issue #1461) one that does not lead toward its own exit while its NEXT SECTION
	 * pick does, or (Issue #1590) any target while the train still awaits its planned departure
	 * ([RejectionCode.TRAIN_DWELLING]) — the [RejectionCode.TARGET_NOT_NEXT_SECTION] / `TARGET_NOT_TOWARD_OWN_EXIT` twin of
	 * the live check in
	 * [cz.vutbr.fit.interlockSim.dispatcher.agents.tools.RequestRouteTool.execute] (Issue #1378). Both
	 * call the same rule, [NextSectionTargets], over the observation's inner and outer block inputs,
	 * and return the same text.
	 *
	 * Gated exactly like the tool: inert when [inOutNames] is empty (every target would look like a
	 * Signal), and applied only to a [RouteScope.Section] request with a non-InOut target — the
	 * destination rule owns any [RouteScope.EndToEnd] request. Inert when the observation carries no
	 * candidate list for the train's input facing the origin (see [NextSectionTargets]).
	 *
	 * The planned dwell comes **before** those filters ([NextSectionTargets.dwellingDenial], Issue #1590,
	 * Copilot review round): they skip exactly the requests a dwelling train could smuggle past the guard —
	 * an InOut exit target, and an EndToEnd request, which the destination rule passes for the train's own
	 * exit.
	 */
	private fun validateRequestRouteNextSection(
		action: DispatchAction.RequestRoute,
		observation: DispatcherObservation
	): ValidationVerdict.Rejected? {
		NextSectionTargets
			.dwellingDenial(
				observation.innerBlockInputs,
				observation.outerBlockInputs,
				action.trainId,
				action.fromEndpointName,
				action.toEndpointName
			)?.let { return ValidationVerdict.Rejected(it) }
		if (inOutNames.isEmpty()) return null
		if (action.scope != RouteScope.Section || action.toEndpointName in inOutNames) return null
		val denial =
			NextSectionTargets.refusalDenial(
				observation.innerBlockInputs,
				observation.outerBlockInputs,
				action.trainId,
				action.fromEndpointName,
				action.toEndpointName
			) ?: return null
		return ValidationVerdict.Rejected(denial)
	}

	private fun validateRequestRoutePathAvailability(
		action: DispatchAction.RequestRoute,
		observation: DispatcherObservation
	): ValidationVerdict.Rejected? {
		val allBlocksBusy =
			observation.blocks.isNotEmpty() &&
				observation.blocks.all { block ->
					block.state != TrackFacility.State.FREE && block.occupantTrainId != action.trainId
				}
		if (allBlocksBusy) {
			return rejected(
				RejectionCode.NO_FREE_PATH,
				"All observable blocks are owned by other trains; no plausible free path to '${action.toEndpointName}'. " +
					"Note: this check is observation-only and incomplete — failed requests surface as " +
					"ALL_PATHS_BLOCKED outcomes next tick."
			)
		}
		return null
	}

	/**
	 * Rejects a route whose two endpoints are both InOuts — a reservation spanning the station from
	 * entry to exit (Issue #936). See [RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT] for what granting
	 * one does to the reservation registry.
	 *
	 * Runs **last** among the `request_route` checks on purpose: more specific diagnoses (wrong
	 * train phase, wrong destination, no free path) are more useful to the model than the shape
	 * complaint, and several existing validator scenarios use an InOut pair incidentally while
	 * testing those other codes.
	 *
	 * Inert when [inOutNames] is empty, or when the network has no Signals at all and a full span
	 * is therefore the only expressible route.
	 */
	private fun validateRequestRouteSpan(action: DispatchAction.RequestRoute): ValidationVerdict.Rejected? {
		if (inOutNames.isEmpty()) return null
		if (validEndpointNames.size <= inOutNames.size) return null
		if (action.fromEndpointName !in inOutNames || action.toEndpointName !in inOutNames) return null
		return rejected(
			RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT,
			"Route '${action.fromEndpointName}' → '${action.toEndpointName}' runs from one end of the " +
				"station to the other: both are entry/exit points, so it holds every block in between. " +
				"Reserve one section at a time, targeting a Signal."
		)
	}

	private fun validateCancelRoute(
		action: DispatchAction.CancelRoute,
		observation: DispatcherObservation
	): ValidationVerdict {
		if (action.trainId.isBlank()) {
			return rejected(RejectionCode.BLANK_ARGUMENT, "trainId must not be blank")
		}

		val trainInList = observation.trains.find { it.trainId == action.trainId }
		val trainInQueue = observation.queued.find { it.trainId == action.trainId }

		if (trainInList == null && trainInQueue == null) {
			return rejected(RejectionCode.UNKNOWN_TRAIN, "Unknown train '${action.trainId}'")
		}

		if (trainInList != null && trainInList.phase == TrainPhase.EXITED) {
			return rejected(
				RejectionCode.TRAIN_ALREADY_EXITED,
				"Train '${action.trainId}' has already exited; no route to cancel"
			)
		}

		val reservation = observation.reservations.find { it.trainId == action.trainId }
		if (reservation == null) {
			return rejected(
				RejectionCode.NO_ROUTE_HELD,
				"Train '${action.trainId}' holds no path reservation; nothing to cancel"
			)
		}

		// Safety check: is the train physically on a reserved block?
		val frontSection = trainInList?.frontSectionName
		if (frontSection != null) {
			val frontBlock = observation.blocks.find { it.blockId == frontSection }
			if (frontBlock != null &&
				frontBlock.state == TrackFacility.State.OCCUPIED &&
				frontBlock.occupantTrainId == action.trainId &&
				frontSection in reservation.blockIds
			) {
				return rejected(
					RejectionCode.TRAIN_ON_RESERVED_BLOCK,
					"Train '${action.trainId}' is currently occupying block '$frontSection', " +
						"which is part of its reservation — unsafe to cancel route mid-transit"
				)
			}
		}

		return ValidationVerdict.Valid
	}

	private fun rejected(
		code: RejectionCode,
		detail: String
	): ValidationVerdict.Rejected = ValidationVerdict.Rejected(code, detail)
}
