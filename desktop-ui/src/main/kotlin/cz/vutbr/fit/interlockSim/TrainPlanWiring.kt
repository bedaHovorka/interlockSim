/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.6 (Issue #1644): the static train plan at wiring.
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.throughRouteCapacityOf
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.ports.TrainPlanHolder
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop

/**
 * Installs [ExampleRegistry.LoopTraffic.trainPlan] of [traffic] into the scoped [TrainPlanHolder] of this context
 * (Issue #1644), with [loop] mapping a train name to its timetable number ([ShuntingLoop.plannedTrainNumberOf]).
 *
 * Called by every shunting-loop wiring with a [ExampleRegistry.LoopTraffic], right after the loop is built, on the
 * thread that builds the context, before `run()` and before any dispatcher or routing thread starts; the plan is built
 * once, by the traffic, and passed as a value. The timetable examples of #1489 carry their plan; every other
 * traffic carries [cz.vutbr.fit.interlockSim.ports.TrainPlan.EMPTY]. No control arm reads the plan.
 *
 * It publishes the traffic's [ExampleRegistry.LoopTraffic.identity] for the run JSON (Issue #1641).
 *
 * It builds, publishes and records the capacity per through route of Issue #1640 for every arm.
 *
 * It also arms the stall deferral of Issue #1675 with the traffic's longest planned dwell
 * ([ShuntingLoop.installStallDeferral]): the same term the idle bound takes, over the train list the run runs. A
 * traffic without planned entries or with no planned dwell arms nothing.
 */
internal fun DefaultSimulationContext.installTrainPlan(
	traffic: ExampleRegistry.LoopTraffic,
	loop: ShuntingLoop
) {
	scope.get<TrainPlanHolder>().install(traffic.trainPlan, loop::plannedTrainNumberOf)
	// Issue #1641: the run end copies the traffic identity into the run JSON (DispatcherRunSummaries).
	scope.publish(traffic.identity)
	loop.installStallDeferral(traffic.longestPlannedDwellSeconds)
	installThroughRouteCapacity(traffic)
}

/**
 * Issue #1640 (traffic-simulation-expert ruling, fork A): builds the capacity per through route of this context with
 * the one builder every arm uses ([throughRouteCapacityOf]), for the traffic's train length and the no-platform station
 * tracks of its plan, publishes it into the scope and records it for the run record. Never derived from an arm's
 * route table, so the value does not depend on the arm; no control arm reads it, and no prompt shows it (Order 8).
 */
private fun DefaultSimulationContext.installThroughRouteCapacity(traffic: ExampleRegistry.LoopTraffic) {
	val capacity = throughRouteCapacityOf(this, traffic.trainLengthMetres, traffic.trainPlan.noPlatformStationTracks)
	scope.publish(capacity)
	getMetricsServices().getMetricsCollectionService().recordThroughRouteCapacity(capacity)
}
