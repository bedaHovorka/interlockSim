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
import cz.vutbr.fit.interlockSim.ports.ConflictingRoutesView
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.sectionIdsOf

/**
 * Build the [ConflictingRoutesView] of [environment] (Issue #1592; ruling of the kotlin-tech-lead): the one public
 * entry over the `internal` [ConflictingRoutesTable], derived with the context's own navigator from the static
 * topology only, with every section named by its `sectionId` and every route key equal to a
 * `RouteTableEntry.routeKey` of the table of [buildRouteTable].
 *
 * Same thread contract as [buildRouteTable]: call it explicitly at wiring, on the thread that builds the context,
 * before `run()` and before any dispatcher or routing thread starts; never in a kDisco process or a control step,
 * and never from a lazy Koin `scoped` get (a first `get` on the routing thread would walk the thread-confined
 * navigator there). Pass the view on as a value. The build warms the navigator's route cache.
 *
 * The view never acts (owner ruling R6): no code on the reservation path reads it. Its first production reader is
 * the R40 count of the SP6 close-out (Issue #1616, `sim.metrics.wireConflictOverlapCount`), a passive observer.
 *
 * @throws IllegalStateException on a derivation error of the table (see [ConflictingRoutesTable.derive])
 */
fun buildConflictingRoutesView(environment: SimulationEnvironment): ConflictingRoutesView {
	val table = ConflictingRoutesTable.derive(environment, environment.getRoutingServices().getTopologyNavigator())
	val sectionIdByName = sectionIdsOf(environment).entries.associate { BlockIdentity.stableBlockId(it.key) to it.value }
	return table.toView(sectionIdByName)
}
