/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.11 (Issue #1675): the stall deferral of a ShuntingLoop that runs planned entries.
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.context.navigation.CandidateBlockerScan
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetDiscovery
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery
import cz.vutbr.fit.interlockSim.context.navigation.extractUniqueBlocks
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator

/**
 * The [StallDeferral] that a [ShuntingLoop] with planned entries and a planned dwell provides (Issue #1675). Built
 * fresh for each verdict from the live state, read only:
 *
 * - the trains are the loop's approved trains ([trains]); a train progresses on its own by
 *   [StallDeferral.progresses], with [held] for the hold table of Issue #1580 and a positive velocity for "moving";
 * - the waiters are the trains whose front stands in [FrontStand.PATH_WAIT]; their candidate routes are the routes
 *   to every next reservation target of the separator they wait at, the search the loop runs for its per-tick
 *   observation ([ReservationTargetQuery.findReservationTargetCandidates]; at an entry InOut, the entry route), each
 *   switch-legal route of a target that leaves through the forward section and ends facing the train being one
 *   alternative ([ReservationTargetDiscovery.forwardRoutesTo], Issue #1986: a route at the rear of the separator backs
 *   nothing);
 * - of those targets only the ones the reservation policy can grant the waiter now count ([grantsTarget]), read from
 *   the loop's latest published block inputs ([inputs]; at most one control step old): while the pick holds out for
 *   the own exit (Issue #1299) or for a track that reaches it (Issue #1655), a route the train will never take backs
 *   nothing;
 * - the blockers of a route are the attributed owners of its blocks and the live switch claims of other trains
 *   ([CandidateBlockerScan.scan], as `MultiTrainLoop.buildWaitForGraph` reads them); a busy block with no attributed
 *   owner adds a blocker that never progresses ([routeBlockers]), so that route backs nothing.
 *
 * Every grantable alternative of a waiter is recorded, so [WaitForGraph.backedWaiters] sees every way the wait can
 * end; a route missed by the search only makes the wait look unbacked, so the stop fires at 180 s as before.
 */
internal class PlannedRunStallDeferral(
	override val hardBoundSeconds: Double,
	private val trains: () -> List<Train>,
	private val held: (String) -> Boolean,
	private val inputs: () -> List<BlockInputObservation>,
	private val targetQuery: ReservationTargetQuery,
	private val discovery: ReservationTargetDiscovery,
	registry: PathReservationRegistry
) : StallDeferral {
	private val blockerScan = CandidateBlockerScan(registry)

	override fun verdict(trainName: String): StallVerdict {
		val present = trains().filterNot { it.terminated() }
		val heldTrains = present.filter { held(it.name) }.map { it.name }.toSet()
		val progressing =
			present
				.filter { train ->
					StallDeferral.progresses(
						stand = train.frontStand,
						moving = train.getVelocity() > 0.0,
						dwelling = train.isStationDwelling || (train.plannedReadySecond != null && train.awaitsPlannedDeparture),
						held = train.name in heldTrains,
						terminated = false
					)
				}.map { it.name }
				.toSet()
		val graph = WaitForGraph()
		val waiters = present.filter { it.frontStand == FrontStand.PATH_WAIT }
		val published = inputs()
		waiters.forEach { waiter -> routesOf(waiter, published).forEach { graph.addRoute(waiter.name, it) } }
		val backed = graph.backedWaiters(progressing, heldTrains)
		val backer = backed[trainName]
		if (backer != null) return StallVerdict(backer, null)
		val unbacked = waiters.map { it.name }.filterTo(linkedSetOf()) { it !in backed }
		return StallVerdict(null, graph.findCycle(within = unbacked))
	}

	/** The candidate routes of [waiter] that the policy can grant it now, each as the trains that block it. */
	private fun routesOf(
		waiter: Train,
		published: List<BlockInputObservation>
	): List<Set<String>> {
		val at = waiter.pathWaitAt as? OrientedPathSeparator ?: return emptyList()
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
		 * ([ReservationTargetPolicy.isHoldingOutForReachingTrack], Issue #1655; usable = not in
		 * [BlockInputObservation.tooShortVia], the #1640 length filter), else every candidate. With no
		 * published input (a waiter at an entry InOut, or before the first control step) every candidate counts.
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

				ReservationTargetPolicy.isHoldingOutForOwnExit(input) -> {
					kind == SeparatorKind.IN_OUT && name == input.destinationName
				}

				ReservationTargetPolicy.isHoldingOutForReachingTrack(input) -> {
					kind == SeparatorKind.SEMAPHORE &&
						name in input.destinationReachableVia &&
						name !in input.tooShortVia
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
