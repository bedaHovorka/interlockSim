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
 * `clear_of` names a signal, switch or exit (ADR part 2 §2.3); a station track is refused `UNKNOWN_ENDPOINT`.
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
			train == forTrain -> {
				Denial.Plain(DenialCode.BLANK_ARGUMENT, "a train cannot be held for itself")
			}

			!view.isActive(train) && view.isQueued(train) -> {
				Denial.Plain(DenialCode.TRAIN_NOT_ADMITTED, "not admitted yet; nothing to hold")
			}

			!view.isActive(train) -> {
				Denial.Plain(DenialCode.UNKNOWN_TRAIN, NOT_IN_RUN)
			}

			!view.isKnown(forTrain) -> {
				Denial.Plain(DenialCode.UNKNOWN_TRAIN, "for_train: $NOT_IN_RUN")
			}

			!view.isKnownName(command.clearOf) -> {
				Denial.Plain(DenialCode.UNKNOWN_ENDPOINT, "clear_of names no signal or track")
			}

			isStationTrackOnly(view, command.clearOf) -> {
				Denial.Plain(DenialCode.UNKNOWN_ENDPOINT, "clear_of takes a signal, switch or exit")
			}

			!clearOfAhead(view.snapshot, view.routeTable, forTrain, command.clearOf) -> {
				Denial.Plain(
					DenialCode.CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN,
					"for_train will not pass it; the hold would never end"
				)
			}

			else -> {
				conflictOf(view, command)
			}
		}
	}

	/**
	 * Whether [name] is a station track and no signal, switch or exit: ADR part 2 §2.3 (the `hold_train` row) lets
	 * `clear_of` name a signal, switch or InOut only. A station track is no point the give-way release latches on
	 * (Issue #1639 review), so a hold for it would never end by itself.
	 */
	private fun isStationTrackOnly(
		view: PlanningView,
		name: String
	): Boolean {
		val entries = view.elementaryEntries()
		val endpoints = view.routeTable.routes.keys
		return entries.any { it.stationTrackName == name } &&
			!view.isInOut(name) &&
			endpoints.none { it.fromName == name || it.toName == name } &&
			entries.none { entry -> name in entry.signalNames || entry.switchSettings.any { it.switchName == name } }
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
			"${conflicting.routeId} blocks for_train",
			conflictAt = ConflictElement(ConflictKind.ROUTE, conflicting.routeId, holder = command.train),
			alternatives = listOf("cancel_route ${conflicting.routeId}")
		)
	}
}
