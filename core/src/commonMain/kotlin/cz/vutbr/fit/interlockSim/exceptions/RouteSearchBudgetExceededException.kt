/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.exceptions

/**
 * An availability probe asked about a pair whose switch-constrained route search ran over its node
 * budget (Issue #1466, owner ruling O8: fail fast).
 *
 * The over-budget search found no answer, so the probe can tell neither a free route nor a blocked
 * one. Before Issue #1466 the probe read the empty answer as "every path blocked", and a train that
 * asked it waited forever behind one budget warning (1B-SP4 D3). Thrown by
 * `PathReservationService.isPathAvailable` and `isPathToAnyNextSemaphoreAvailable`; inside a simulation
 * process (the `InOutWorker` entry condition) it ends the run as a process failure (Issue #1112).
 * A `reservePath` over budget answers `RouteSearchInconclusive` since Issue #1464, where it answered `NoPathExists`.
 *
 * Not a [TrackOperationException]: the `InOutWorker` entry condition catches that type and keeps
 * waiting, which is exactly what an over-budget answer must not do.
 *
 * @property start name of the start separator of the search
 * @property target name of the target separator of the search
 * @property nodeBudget the node budget the search exhausted
 * @property expandedNodes nodes the search expanded before it stopped
 */
class RouteSearchBudgetExceededException(
	val start: String,
	val target: String,
	val nodeBudget: Int,
	val expandedNodes: Int
) : SimulationException(
		"Route search from $start to $target ran over its node budget ($nodeBudget nodes, " +
			"$expandedNodes expanded): the availability of the route is unknown"
	)
