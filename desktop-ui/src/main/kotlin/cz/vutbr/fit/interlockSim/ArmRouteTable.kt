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

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTable

/**
 * The route table of one arm of `ExampleRegistry.wireDispatcherAgent` (Issue #1588, PR 1; owner ruling R44 and the
 * ruling of the traffic-simulation-expert of 2026-12-08), chosen at wiring, on the thread that builds [context],
 * before `run()` and before any dispatcher or routing thread starts:
 *
 * - [offThreadArm] (the LLM arm and its replay, the arms with a routed pipeline): the table built by
 *   [buildRouteTable], one value for the routed translator, the applier's inline translator, the hold port and the
 *   replay feeder;
 * - otherwise (the planner-less arm: the rule-based control arms, console and GUI): [RouteTable.EMPTY], and no table
 *   is built, so no route cache is warmed in a control arm.
 *
 * `EmptyRouteTableTripwireTest` pins this function as the only place of `:desktop-ui` that names the empty table.
 * When #1443 part (b) gives the operator a V2 producer, that leaf passes the built table to the GUI arms and moves
 * the pin.
 */
internal fun armRouteTableOf(
	context: SimulationEnvironment,
	offThreadArm: Boolean
): RouteTable = if (offThreadArm) buildRouteTable(context) else RouteTable.EMPTY
