/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issues #1675 and #1976: who waits for whom in a ShuntingLoop with a dispatcher.
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.context.navigation.CandidateBlockerScan
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathResult
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetDiscovery
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery
import cz.vutbr.fit.interlockSim.context.navigation.TrainNavigationService
import cz.vutbr.fit.interlockSim.context.navigation.extractUniqueBlocks
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator

/**
 * The [StallDeferral] of a [ShuntingLoop] with a dispatcher (Issues #1675, #1976). Each [picture] is built fresh from
 * the live state, read only, over the loop's approved trains ([trains]):
 *
 * - **A train that progresses** by [StallDeferral.progresses], faster than [StallDeferral.MOVING_ABOVE_MPS] for "moving".
 *   A held train that still moves is one of them, whatever its hold.
 * - **A held train** ([holds], Issue #1580) that stands, also in a station stop, is judged by its hold alone, before its
 *   signal and route: a hold until a known time ends like a dwell, so it progresses; a give-way hold waits for its other
 *   train, as one route blocked by that train; an emergency hold, or one whose end is not known, backs nothing
 *   (railway-civil-engineer, #1976).
 * - **A train at a signal** ([FrontStand.SIGNAL]) is judged by who ends its wait. With its route set and the signal
 *   allowing it starts in this instant and progresses. With its route set and the signal at STOP only the dispatcher
 *   can clear the signal, so it backs nothing. When its route was taken away it waits like the next group.
 * - **A waiter** ([FrontStand.PATH_WAIT]): its candidate routes are the routes to every next reservation target of the
 *   separator it waits at, the search the loop runs for its per-tick observation
 *   ([ReservationTargetQuery.findReservationTargetCandidates]; at an entry InOut, the entry route), each switch-legal
 *   route of a target that leaves through the forward section and ends facing the train being one alternative
 *   ([ReservationTargetDiscovery.forwardRoutesTo], Issue #1986: a route at the rear of the separator backs nothing).
 *
 * Of those targets only the ones the reservation policy can grant the waiter now count ([grantsTarget]), read from
 * the loop's latest published block inputs ([inputs]; at most one control step old): a route the train will never
 * take backs nothing. The blockers of a route are the attributed owners of its blocks and the live switch claims of
 * other trains ([CandidateBlockerScan.scan], as `MultiTrainLoop.buildWaitForGraph` reads them); a busy block with no
 * attributed owner adds a blocker that never progresses ([routeBlockers]). A route with no blocker is free: only a
 * command is missing, so it backs nothing.
 *
 * Every grantable alternative of a waiter is recorded, so [WaitForGraph.backedWaiters] sees every way the wait can
 * end; a route missed by the search only makes the wait look unbacked.
 */
internal class LoopStallDeferral(
	private val trains: () -> List<Train>,
	private val holds: () -> TrainHoldEvaluator?,
	private val inputs: () -> List<BlockInputObservation>,
	private val targetQuery: ReservationTargetQuery,
	private val discovery: ReservationTargetDiscovery,
	private val navigation: TrainNavigationService,
	registry: PathReservationRegistry
) : StallDeferral {
	private val blockerScan = CandidateBlockerScan(registry)
	private var longWaitWarned = false

	override fun claimLongWaitWarning(): Boolean = !longWaitWarned.also { longWaitWarned = true }

	override fun picture(): WaitPicture = PictureBuilder().build()

	/** What one train does, and for a waiter its routes, each as the trains that block it. */
	private sealed interface Stance {
		data object Progresses : Stance

		data object AtStop : Stance

		/** Backs nothing and waits for no train. */
		data object Stuck : Stance

		class Waits(
			val routes: List<Set<String>>
		) : Stance
	}

	private inner class PictureBuilder {
		private val published = inputs()
		private val holdTable = holds()
		private val graph = WaitForGraph()

		fun build(): WaitPicture {
			val stances = trains().filterNot { it.terminated() }.associate { it.name to stanceOf(it) }
			val waiting = stances.mapNotNull { (name, stance) -> (stance as? Stance.Waits)?.let { name to it.routes } }.toMap()
			waiting.forEach { (name, routes) -> routes.forEach { graph.addRoute(name, it) } }
			val progressing = stances.filterValues { it == Stance.Progresses }.keys
			// CandidateBlockerScan.scan never attributes a block or switch to the waiter itself, so an empty blocker
			// set is the only "free" shape (WaitForGraph.addRoute strips self-blockers).
			return WaitPicture(
				progressing = progressing,
				backed = graph.backedWaiters(progressing),
				freeRoute = waiting.filter { (name, routes) -> routes.any { route -> route.isEmpty() } }.keys,
				atStop = stances.filterValues { it == Stance.AtStop }.keys,
				waiters = waiting.keys,
				graph = graph
			)
		}

		private fun stanceOf(train: Train): Stance {
			val held = holdTable?.isHeld(train.name) == true
			val progresses =
				StallDeferral.progresses(
					stand = train.frontStand,
					moving = train.getVelocity() > StallDeferral.MOVING_ABOVE_MPS,
					dwelling = train.isStationDwelling || (train.plannedReadySecond != null && train.awaitsPlannedDeparture),
					held = held,
					terminated = false
				)
			if (progresses) return Stance.Progresses
			if (held) return heldStance(holdTable.holdReleaseOf(train.name))
			return when (train.frontStand) {
				FrontStand.PATH_WAIT -> Stance.Waits(routesOf(train))
				FrontStand.SIGNAL -> signalStance(train)
				FrontStand.NO_PATH_RETRY, null -> Stance.Stuck
			}
		}

		private fun heldStance(release: HoldRelease?): Stance =
			when (release) {
				is HoldRelease.AtSimTime -> Stance.Progresses
				is HoldRelease.AfterTrainClears -> Stance.Waits(listOf(setOf(release.trainId)))
				HoldRelease.OnRelease, null -> Stance.Stuck
			}

		private fun signalStance(train: Train): Stance {
			val at = train.standsAt ?: return Stance.Stuck
			return when {
				navigation.findReservedPathForTrain(train.name, at) !is PathResult.Available -> Stance.Waits(routesOf(train))
				allows(at) -> Stance.Progresses
				else -> Stance.AtStop
			}
		}

		/**
		 * The aspect the train's reserved target shows. Both [FrontStand.SIGNAL] mark sites pass a
		 * [DynamicRailSemaphore] today; the [DynamicInOut] branch is fail-safe and untested by name.
		 */
		private fun allows(at: DynamicPathSeparator): Boolean =
			when (at) {
				is DynamicRailSemaphore -> at.signal.isAllowing()
				is DynamicInOut -> at.inSemaphore.signal.isAllowing()
				else -> false
			}

		/** The candidate routes of [waiter] that the policy can grant it now, each as the trains that block it. */
		private fun routesOf(waiter: Train): List<Set<String>> {
			val at = waiter.standsAt as? OrientedPathSeparator ?: return emptyList()
			val input = (at as? DynamicRailSemaphore)?.let { waiterInput(published, waiter.name, it.name) }
			return targetQuery
				.findReservationTargetCandidates(at, null)
				.filter { candidate ->
					val target = candidate.toCandidateTarget()
					grantsTarget(input, target.name, target.kind)
				}.flatMap { candidate ->
					discovery.forwardRoutesTo(at, candidate.separator).map { path ->
						val blocked = blockerScan.scan(waiter.name, 0, extractUniqueBlocks(path))
						routeBlockers(blocked.blockedBlocks.values, blocked.lockedSwitches.values)
					}
				}
		}
	}

	internal companion object {
		/**
		 * The blocker that stands for a busy block with no attributed owner (an #893-shape ghost or a stale
		 * occupancy): never a train, so it never progresses and never backs.
		 */
		const val UNATTRIBUTED_BLOCKER: String = "<unattributed busy block>"

		/**
		 * The blockers of one route: the owners of its busy blocks ([blockOwners], `null` for a busy block with no
		 * attributed owner) and of its claimed switches ([switchOwners]). A `null` owner becomes
		 * [UNATTRIBUTED_BLOCKER], so a route that holds one backs nothing (traffic-simulation-expert review of #1680).
		 */
		fun routeBlockers(
			blockOwners: Collection<String?>,
			switchOwners: Collection<String>
		): Set<String> = (blockOwners.map { it ?: UNATTRIBUTED_BLOCKER } + switchOwners).toSet()

		/**
		 * Whether the reservation policy can grant a waiter with the published block input [input] the target
		 * [name] of [kind] (traffic-simulation-expert review of #1680): only its own exit while the pick holds out
		 * for it ([ReservationTargetPolicy.isHoldingOutForOwnExit], Issue #1299), only a usable signal from which its
		 * own exit is reachable while a planned train holds out for one
		 * ([ReservationTargetPolicy.isHoldingOutForReachingTrack], Issue #1655), else every candidate. Never a track
		 * too short for the train ([BlockInputObservation.tooShortVia], the #1640 length filter). With no
		 * published input (a waiter at an entry InOut, or before the first control step) every candidate counts.
		 * Known limit (#1976): so does a track too short for the train then, which can show a support or a free
		 * route that the train does not have.
		 */
		fun grantsTarget(
			input: BlockInputObservation?,
			name: String,
			kind: SeparatorKind
		): Boolean =
			when {
				input == null -> {
					true
				}

				kind == SeparatorKind.SEMAPHORE && name in input.tooShortVia -> {
					false
				}

				ReservationTargetPolicy.isHoldingOutForOwnExit(input) -> {
					kind == SeparatorKind.IN_OUT && name == input.destinationName
				}

				ReservationTargetPolicy.isHoldingOutForReachingTrack(input) -> {
					kind == SeparatorKind.SEMAPHORE && name in input.destinationReachableVia
				}

				else -> {
					true
				}
			}

		/**
		 * The published block input of [waiter] toward the signal [signalName] it waits at: the one whose owner is
		 * the waiter and whose train approaches that signal, or `null` when none is published.
		 */
		fun waiterInput(
			published: List<BlockInputObservation>,
			waiter: String,
			signalName: String
		): BlockInputObservation? =
			published.firstOrNull {
				it.ownerTrainId == waiter && it.towardSemaphoreName == signalName && it.isApproachingThisInput
			}
	}
}
