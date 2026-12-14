/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline

/**
 * Hands the queue gauge of [context]'s dispatcher runtime the arm's queues (Issue #1624): the high-level hand-off and
 * the low-level queue of [routed] (`null` on an arm without the routing thread, whose low-level queue is inline and
 * posted and drained in one call) and the arm's [emergency] queue. Called at wiring, before the first run.
 */
internal fun attachQueueGauge(
	context: SimulationContext,
	routed: RoutedPipeline?,
	emergency: EmergencyCommandQueue
) {
	context.scope
		.get<DispatcherRuntime>()
		.queueGauge
		.attach(routed?.handOff, routed?.queue, emergency)
}
