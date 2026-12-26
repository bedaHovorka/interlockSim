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

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.ports.RouteTable

/**
 * Build the frozen [RouteTable] of [environment] (Issue #1588, PR 1; ruling of the kotlin-tech-lead): the one public
 * entry over the `internal` [RouteTableBuilder], with the context's own bounded navigator and the `Station`
 * platform-track names.
 *
 * Call it explicitly at wiring, on the thread that builds the context, before `run()` and before any dispatcher or
 * routing thread starts; never in a kDisco process or a control step, and never from a lazy Koin `scoped` get (a
 * first `get` on the routing thread would walk the thread-confined navigator there and break the publication
 * contract of [RouteTable]). Pass the table on as a value. The build warms the navigator's route cache.
 *
 * Only an arm that can send a V2 command or a hold calls it (owner ruling R44): the LLM arm, its replay and the
 * scripted twins. The rule-based arms (`wireSynchronousDispatcher`, the planner-less `wireDispatcherAgent`) and
 * `:fast-sim` keep [RouteTable.EMPTY].
 *
 * @throws IllegalStateException on a derivation error of the shared walk (see [RouteTableBuilder.build])
 */
fun buildRouteTable(environment: SimulationEnvironment): RouteTable = RouteTableBuilder.build(environment)
