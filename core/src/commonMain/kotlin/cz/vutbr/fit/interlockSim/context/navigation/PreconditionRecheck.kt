/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.isFreeOrOwnedBy
import cz.vutbr.fit.interlockSim.ports.denial.PreconditionChangedText
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The commit-time re-check of a [PlannedRoute] (Issue #1465, SP3.10, ruling R1/R2): does the live state at
 * the drain still satisfy what the plan needs? Read-only: it reserves, locks, clears and records nothing,
 * so a refusal needs no rollback and is not contention.
 *
 * Each condition uses the very predicate of the later step that guards it, so on the same live state "the
 * re-check passes" means "today's pipeline does not refuse for that reason", and a fresh plan commits
 * exactly as a request without one:
 * 1. **Origin**: the contiguity of Step 0 ([RouteCandidateScreen.isContiguousStart]).
 * 2. **Sections**, in travel order: free or the train's own, the predicate of Step 2b. A reroute's replacement
 *    ([PlannedRoute.sectionsMustBeFree], Issue #1639) needs every section FREE: a section the train still holds
 *    is in the approach lock of the route it released, and the replacement is refused on it.
 * 3. **Switches**, in travel order: no live foreign claim, and no lock in another position that Step 2e.5
 *    would not take back -- the checks of `SwitchConfigurator.switchOwnershipPreCheck` after Step 2e.5. A
 *    stale foreign claim and an orphan lock count as free (Step 2e.5 reclaims them); a free switch in the
 *    other position counts as free (the commit throws it).
 * 4. **Route** ([routeChange]): the planned sections are one of the live candidates; checked by the caller
 *    when the restricted candidate list is empty.
 *
 * The ticks are copied from the plan into the refusal; this class reads no tick source.
 */
internal class PreconditionRecheck(
	private val registry: PathReservationRegistry,
	private val candidateScreen: RouteCandidateScreen
) {
	/** The first unmet condition of [planned] for [trainId], origin, then sections, then switches; `null` if all hold. */
	fun firstChange(
		trainId: String,
		start: DynamicPathSeparator,
		planned: PlannedRoute
	): PathReservationService.ReservationResult.PreconditionChanged? =
		originChange(trainId, start, planned)
			?: sectionChange(trainId, planned)
			?: switchChange(trainId, planned)

	/** The refusal for a plan whose sections are not a live candidate of `(start, target)`. */
	fun routeChange(
		trainId: String,
		planned: PlannedRoute,
		fromName: String,
		toName: String
	): PathReservationService.ReservationResult.PreconditionChanged =
		refusal(
			trainId,
			planned,
			PreconditionChange(PreconditionChangeKind.ROUTE, planned.routeKey),
			PreconditionChangedText.notARoute(planned.routeKey, fromName, toName)
		)

	private fun originChange(
		trainId: String,
		start: DynamicPathSeparator,
		planned: PlannedRoute
	) = if (candidateScreen.isContiguousStart(trainId, start)) {
		null
	} else {
		refusal(
			trainId,
			planned,
			PreconditionChange(PreconditionChangeKind.ORIGIN, planned.fromName),
			PreconditionChangedText.originNotContiguous(planned.fromName, trainId)
		)
	}

	private fun sectionChange(
		trainId: String,
		planned: PlannedRoute
	) = planned.sections
		.distinctBy { it.block }
		.firstOrNull { section ->
			if (planned.sectionsMustBeFree) {
				section.block.getState() != TrackFacility.State.FREE
			} else {
				!section.block.isFreeOrOwnedBy(trainId)
			}
		}?.let { section ->
			val holder = section.block.trainName
			val detail =
				if (holder == trainId) {
					PreconditionChangedText.approachLock(section.sectionId)
				} else {
					PreconditionChangedText.sectionHeld(section.sectionId, holder)
				}
			refusal(
				trainId,
				planned,
				PreconditionChange(PreconditionChangeKind.SECTION, section.sectionId, holder = holder),
				detail
			)
		}

	private fun switchChange(
		trainId: String,
		planned: PlannedRoute
	): PathReservationService.ReservationResult.PreconditionChanged? {
		for (setting in planned.switches) {
			val switch = setting.switch
			val owner = registry.getSwitchOwner(switch)
			val foreign = registry.isOwnedByOtherTrain(switch, trainId)
			val reclaimable = foreign && registry.isStaleSwitchOwnership(switch)
			val change =
				PreconditionChange(
					PreconditionChangeKind.SWITCH,
					setting.switchName,
					holder = owner?.takeIf { foreign },
					held = switch.conf,
					required = setting.conf
				)
			if (foreign && !reclaimable) {
				return refusal(
					trainId,
					planned,
					change,
					PreconditionChangedText.switchClaimed(setting.switchName, owner, switch.conf, setting.conf)
				)
			}
			if (switch.locked && switch.conf != setting.conf && owner != null && !reclaimable) {
				return refusal(
					trainId,
					planned,
					change,
					PreconditionChangedText.switchLocked(setting.switchName, switch.conf, setting.conf)
				)
			}
		}
		return null
	}

	private fun refusal(
		trainId: String,
		planned: PlannedRoute,
		change: PreconditionChange,
		tail: String
	): PathReservationService.ReservationResult.PreconditionChanged {
		val reason = PreconditionChangedText.detail(planned.snapshotTick, planned.drainTick, tail)
		// Deliberately outside the counted `reservePath: refused` family: a stale plan is not contention.
		logger.info {
			"reservePlannedPath: precondition changed for '$trainId' " +
				"(N=${planned.snapshotTick}, D=${planned.drainTick}): $tail"
		}
		return PathReservationService.ReservationResult.PreconditionChanged(
			planned.snapshotTick,
			planned.drainTick,
			change,
			reason
		)
	}
}
