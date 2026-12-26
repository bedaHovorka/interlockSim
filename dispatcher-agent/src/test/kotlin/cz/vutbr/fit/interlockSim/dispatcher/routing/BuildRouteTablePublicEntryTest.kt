/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * Issue #1588 (PR 1): code outside `:core` builds the route table through the one public entry,
 * [buildRouteTable], on the thread that builds the context, before any run. `RouteTableBuilder` stays `internal`.
 */
class BuildRouteTablePublicEntryTest : DispatcherKoinTestBase() {
	@Test
	fun `the public entry builds the frozen route table of a context`() {
		val context = TestFixtures.newShuntingSimulationContext()
		val inOuts = context.getInOuts().map { it.name }

		val table = buildRouteTable(context)

		assertThat(table.pairs, name = "elementary pairs").isNotEmpty()
		assertThat(table.throughRoutes.size, name = "through pairs").isEqualTo(inOuts.size * (inOuts.size - 1))
		val entry = inOuts.first()
		assertThat(table.firstOfferedEntryRoute(entry), name = "first offered route from $entry").isNotNull()
		assertThat(table.lookup(entry, table.pairs.first { it.fromName == entry }.toName))
			.isNotNull()
			.isInstanceOf<RouteLookup.Found>()
	}

	@Test
	fun `two builds of one context give equal tables`() {
		val context = TestFixtures.newShuntingSimulationContext()

		assertThat(buildRouteTable(context)).isEqualTo(buildRouteTable(context))
	}
}
