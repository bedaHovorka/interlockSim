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

import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.ports.RouteTable

/**
 * The command path of an LLM example's arm, as `ExampleRegistry.applierOf` wires it (Issue #1588): the [routed]
 * pipeline of an off-thread arm (`null` for the rule-based arms) and the arm's [routeTable], built at wiring.
 */
internal data class ArmCommandPath(
	val routed: RoutedPipeline?,
	val routeTable: RouteTable
)
