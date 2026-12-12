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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.ports.clearOfAhead
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.passes

/**
 * The pre-checks of `hold_train(train, for_train, clear_of)` (ADR part 2 §2.3). The hold itself, and when it
 * ends, is the low-level `Hold` on the train-lifecycle port (#1483).
 *
 * The conflict rule (RCE 1a): a held train whose route is already set can lock what the other train needs,
 * a mutual block. So the hold is refused `HOLD_CONFLICTS_WITH_ROUTE` when a live route of `train` shares a
 * section with a live route of `for_train`, or with a route-table route of `for_train`, from where it may
 * start next, that passes `clear_of`. The refusal names that route of `train`; the way out is to cancel it.
 *
 * The far-side rule (owner ruling 2026-11-28, #1483): a hold whose `for_train` X will never pass `clear_of` P is
 * refused `CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN`, at O and at N alike
 * ([cz.vutbr.fit.interlockSim.ports.forTrainWillPass]). The port refuses the same
 * hold `DROPPED_INVALID` at D, on the drain state of D - the effects the drain's own earlier commands
 * have already had ([cz.vutbr.fit.interlockSim.ports.LiveDrainState], Issue #1581) - read in the hold's
 * own turn of the drain.
 *
 * @since Issue #1480 (Goal 9B SP5.7); far-side rule since Issue #1483
 */
internal object HoldTranslation {
	fun refusalOf(
		view: PlanningView,
		command: HighLevelCommand.HoldTrain
	): Denial? {
		val train = command.train
		val forTrain = command.forTrain
		return when {
			train == forTrain ->
				Denial.Plain(DenialCode.BLANK_ARGUMENT, "A train cannot be held for itself ('$train')")
			!view.isActive(train) && view.isQueued(train) ->
				Denial.Plain(DenialCode.TRAIN_NOT_ADMITTED, "Train '$train' is not admitted yet; nothing to hold")
			!view.isActive(train) -> Denial.Plain(DenialCode.UNKNOWN_TRAIN, "Unknown train '$train'")
			!view.isKnown(forTrain) -> Denial.Plain(DenialCode.UNKNOWN_TRAIN, "Unknown train '$forTrain'")
			!view.isKnownName(command.clearOf) ->
				Denial.Plain(DenialCode.UNKNOWN_ENDPOINT, "Unknown point '${command.clearOf}'")
			!clearOfAhead(view.snapshot, view.routeTable, forTrain, command.clearOf) ->
				Denial.Plain(
					DenialCode.CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN,
					"Train '$forTrain' will not pass '${command.clearOf}' on its way to its exit; the hold would never end"
				)
			else -> conflictOf(view, command)
		}
	}

	private fun conflictOf(
		view: PlanningView,
		command: HighLevelCommand.HoldTrain
	): Denial? {
		val otherSections =
			view.routesOf(command.forTrain).flatMap { it.sectionIds } +
				view
					.routesFrom(view.originsOf(command.forTrain))
					.filter { passes(it, command.clearOf) }
					.flatMap { it.sectionIds }
		val conflicting =
			view.routesOf(command.train).firstOrNull { route -> route.sectionIds.any { it in otherSections } }
				?: return null
		return Denial.Plain(
			DenialCode.HOLD_CONFLICTS_WITH_ROUTE,
			"Train '${command.train}' holds route ${conflicting.routeId}, which conflicts with the way of train " +
				"'${command.forTrain}' past ${command.clearOf}; cancel the route first",
			conflictAt = ConflictElement(ConflictKind.ROUTE, conflicting.routeId, holder = command.train),
			alternatives = listOf("cancel_route ${conflicting.routeId}")
		)
	}
}
