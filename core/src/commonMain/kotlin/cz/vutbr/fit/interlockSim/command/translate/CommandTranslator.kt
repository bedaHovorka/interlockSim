/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial

/**
 * The translator of the Goal 9B command model (command-model ADR part 1 §1-§2, part 2 §2.4): a pure
 * function of (planning snapshot N, route table, ordered high-level commands) to low-level commands.
 *
 * - **Inputs only** the [DispatchLoopSnapshot], the #1471 [RouteTable] and the commands. It never calls a
 *   reservation, navigator or route-finder method and never reads live state, the wall clock, a random
 *   value or the #1488 ranking (`TranslatorIsolationArchitectureTest`,
 *   `TranslatorNeverReadsRankingArchitectureTest`). It never breaks a tie by cost: an ambiguous target
 *   is refused with `AMBIGUOUS_TARGET`.
 * - **Thread.** Inline arms (the rule-based arms, `*Sync`, `:fast-sim`, the CI twins) call it on the
 *   simulation thread inside the control step, after the tick's observation is published and before the
 *   drain, so O = N = D. The routing thread of #1481 calls it off the simulation thread on the latest
 *   published snapshot.
 * - **Meaning kept.** Today's commands translate with no change of meaning: `ReservePath`, V1
 *   `request_route` and V1 `cancel_route` pass their names through and raise nothing; only the translation
 *   of a `ReservePath` sets `SetRoute.countsBlockTransition` (ADR part 2 §2.4). The one exception is a
 *   `ReservePath` or `request_route` for a train that has not entered (queued, or approved with no front
 *   section and no route) whose origin is not its entry InOut: it is refused `ORIGIN_NOT_AT_TRAIN_POSITION`
 *   ([NotEnteredOriginGuard], Issue #1657); that rule reads the table's InOut names.
 *
 * A refused command is recorded with `tick` = N and does not stop the rest of the batch; the drain
 * re-checks every translated command against live state at D (#1465).
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
object CommandTranslator {
	/**
	 * Translates [commands], one cycle's high-level batch, against [snapshot] (N).
	 *
	 * @param author the author of the batch; every low-level command inherits it. `null` only for a command
	 *   that reached an applier without an author (#1477).
	 * @param cycleId the cycle the batch comes from
	 * @param observedTick O, the tick of the snapshot the cycle observed; N for an inline call
	 * @param firstParentSeq the position of the first command in its cycle's high-level batch; non-zero when
	 *   an arm translates a cycle command by command
	 */
	fun translate(
		snapshot: DispatchLoopSnapshot,
		routeTable: RouteTable,
		commands: List<HighLevelCommand>,
		author: ActionAuthor?,
		cycleId: Long,
		observedTick: Long = snapshot.tick,
		firstParentSeq: Long = 0L
	): Translation {
		val view = PlanningView(snapshot, routeTable)
		val lowLevel = mutableListOf<LowLevelCommand>()
		val refusals = mutableListOf<TranslationRefusal>()
		val emergency = mutableListOf<LowLevelCommand.Restricting>()
		commands.forEachIndexed { index, command ->
			val parentSeq = firstParentSeq + index
			when (val outcome = translateOne(view, command, author, parentSeq)) {
				is Outcome.Commands -> lowLevel += outcome.commands
				is Outcome.Emergency -> emergency += outcome.command
				is Outcome.Refused -> refusals += TranslationRefusal(parentSeq, command, view.tick, outcome.denial)
			}
		}
		return Translation(LowLevelBatch(cycleId, observedTick, snapshot.tick, lowLevel), refusals, emergency)
	}

	/**
	 * The pre-check of one [command] against [snapshot]: the refusal [translate] would record for it on the
	 * same snapshot, or `null` when it would translate. A V2 tool runs it at O; the translation runs the
	 * same rule at N (ADR part 1 §1, requirement 2).
	 */
	fun preCheck(
		snapshot: DispatchLoopSnapshot,
		routeTable: RouteTable,
		command: HighLevelCommand
	): TranslationRefusal? {
		val outcome = translateOne(PlanningView(snapshot, routeTable), command, author = null, parentSeq = 0L)
		return (outcome as? Outcome.Refused)?.let { TranslationRefusal(0L, command, snapshot.tick, it.denial) }
	}

	private fun translateOne(
		view: PlanningView,
		command: HighLevelCommand,
		author: ActionAuthor?,
		parentSeq: Long
	): Outcome =
		when (command) {
			is HighLevelCommand.ApproveTrain -> {
				one(LowLevelCommand.AdmitTrain(command.train, author, parentSeq))
			}

			is HighLevelCommand.NoOp -> {
				Outcome.Commands(emptyList())
			}

			is HighLevelCommand.ReservePath -> {
				NotEnteredOriginGuard.refusalOf(view, command.train, command.fromSemaphoreName)
					?: one(
						LowLevelCommand.SetRoute(
							train = command.train,
							fromName = command.fromSemaphoreName,
							toName = command.toTargetName,
							routeKey = null,
							precondition = null,
							countsBlockTransition = true,
							author = author,
							parentSeq = parentSeq
						)
					)
			}

			is HighLevelCommand.RequestRoute -> {
				NotEnteredOriginGuard.refusalOf(view, command.train, command.fromName)
					?: one(
						LowLevelCommand.RequestTrainRoute(command.train, command.fromName, command.toName, author, parentSeq)
					)
			}

			is HighLevelCommand.CancelTrainRoutes -> {
				one(LowLevelCommand.ReleaseTrainRoutes(command.train, author, parentSeq))
			}

			is HighLevelCommand.SetRoute -> {
				SetRouteTranslation(view, author, parentSeq).setRoute(command.train, command.target, command.via)
			}

			is HighLevelCommand.Reroute -> {
				SetRouteTranslation(view, author, parentSeq).reroute(command)
			}

			is HighLevelCommand.CancelRoute -> {
				RouteIdTranslation.cancel(view, command, author, parentSeq)
			}

			is HighLevelCommand.RenewRoute -> {
				RouteIdTranslation.renew(view, command, author, parentSeq)
			}

			is HighLevelCommand.HoldTrain -> {
				HoldTranslation.refusalOf(view, command)?.let { Outcome.Refused(it) }
					?: one(
						LowLevelCommand.Hold(
							command.train,
							HoldRelease.AfterTrainClears(command.forTrain, command.clearOf),
							author,
							parentSeq
						)
					)
			}

			is HighLevelCommand.ReleaseHold -> {
				one(LowLevelCommand.ReleaseHold(command.train, author, parentSeq))
			}
		}

	private fun one(command: LowLevelCommand): Outcome = Outcome.Commands(listOf(command))
}

/** What one high-level command translates to. */
internal sealed interface Outcome {
	/** Low-level commands for the routing batch (none for a `no_op`). */
	data class Commands(
		val commands: List<LowLevelCommand>
	) : Outcome

	/**
	 * A restricting command for the emergency channel, outside the routing batch: the translation of
	 * `cancel_route` with `emergency` ([RouteIdTranslation]). The routed arm never translates one (the V2 tool posts
	 * it to the emergency queue directly, Issue #1735); the inline pipeline posts it.
	 */
	data class Emergency(
		val command: LowLevelCommand.Restricting
	) : Outcome

	/** A refusal at N. */
	data class Refused(
		val denial: Denial
	) : Outcome
}
