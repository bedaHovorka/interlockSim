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
import cz.vutbr.fit.interlockSim.context.navigation.DEFAULT_MAX_PATH_DEPTH
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.context.navigation.extractUniqueBlocks
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator

/**
 * The [StallDeferral] that a [ShuntingLoop] with planned entries and a planned dwell provides (Issue #1675). Built
 * fresh for each verdict from the live state, read only:
 *
 * - the trains are the loop's approved trains ([trains]); a train progresses on its own by
 *   [StallDeferral.progresses], with [held] for the hold table of Issue #1580;
 * - the waiters are the trains whose front stands in [FrontStand.PATH_WAIT]; their candidate routes are the routes
 *   to every next reservation target of the separator they wait at, the search the loop runs for its per-tick
 *   observation ([ReservationTargetQuery.findReservationTargetCandidates]; at an entry InOut, the entry route), each
 *   switch-legal route of a target being one alternative;
 * - the blockers of a route are the attributed owners of its blocks and the live switch claims of other trains
 *   ([CandidateBlockerScan.scan], as `MultiTrainLoop.buildWaitForGraph` reads them).
 *
 * Every alternative of a waiter is recorded, so [WaitForGraph.backedWaiters] sees every way the wait can end; a route
 * missed by the search, or a busy block with no attributed owner (a route that looks free), only makes the wait look
 * unbacked, so the stop fires at 180 s as before.
 */
internal class PlannedRunStallDeferral(
	override val hardBoundSeconds: Double,
	private val trains: () -> List<Train>,
	private val held: (String) -> Boolean,
	private val targetQuery: ReservationTargetQuery,
	private val navigator: TopologyNavigator,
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
						dwelling = train.isStationDwelling || (train.plannedReadySecond != null && train.awaitsPlannedDeparture),
						held = train.name in heldTrains,
						terminated = false
					)
				}.map { it.name }
				.toSet()
		val graph = WaitForGraph()
		val waiters = present.filter { it.frontStand == FrontStand.PATH_WAIT }
		waiters.forEach { waiter -> routesOf(waiter).forEach { graph.addRoute(waiter.name, it) } }
		val backed = graph.backedWaiters(progressing, heldTrains)
		val backer = backed[trainName]
		if (backer != null) return StallVerdict(backer, null)
		val unbacked = waiters.map { it.name }.filterTo(linkedSetOf()) { it !in backed }
		return StallVerdict(null, graph.findCycle(within = unbacked))
	}

	/** The candidate routes of [waiter], each as the trains that block it. */
	private fun routesOf(waiter: Train): List<Set<String>> {
		val at = waiter.pathWaitAt as? OrientedPathSeparator ?: return emptyList()
		return targetQuery.findReservationTargetCandidates(at, null).flatMap { candidate ->
			navigator.findAllSwitchConstrainedPaths(at, candidate.separator, DEFAULT_MAX_PATH_DEPTH).map { path ->
				val blocked = blockerScan.scan(waiter.name, 0, extractUniqueBlocks(path))
				(blocked.blockedBlocks.values.filterNotNull() + blocked.lockedSwitches.values).toSet()
			}
		}
	}
}
