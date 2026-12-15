/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.navigation.buildConflictingRoutesView
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.ConflictType
import cz.vutbr.fit.interlockSim.ports.ModelStatus
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * Issue #1592: code outside `:core` builds the conflicting-routes view through the one public entry,
 * [buildConflictingRoutesView], on the thread that builds the context, before any run. `ConflictingRoutesTable`
 * stays `internal`; the view joins the route table of [buildRouteTable] by route key.
 */
class BuildConflictingRoutesViewPublicEntryTest : DispatcherKoinTestBase() {
	@Test
	fun `the public entry builds the conflicting-routes view of a context`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		val routeKeys =
			buildRouteTable(context)
				.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.mapNotNull { it.routeKey }
				.toSet()

		val view = buildConflictingRoutesView(context)

		assertThat(view.rows, name = "conflicting pairs").isNotEmpty()
		assertThat(view.rows.all { it.routeA in routeKeys && it.routeB in routeKeys }, name = "keys join the route table")
			.isTrue()
		assertThat(view.notEnforcedRows, name = "not-enforced pairs on the shunting loop").isEmpty()
		assertThat(view.notModelled, name = "table-level marks")
			.isEqualTo(mapOf(ConflictType.FLANK to ModelStatus.NOT_MODELLED, ConflictType.OVERLAP to ModelStatus.NOT_MODELLED))
		val first = view.rows.first()
		assertThat(view.conflictBetween(first.routeB, first.routeA), name = "either order").isEqualTo(first)
	}

	@Test
	fun `two builds of one context give equal views`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()

		assertThat(buildConflictingRoutesView(context)).isEqualTo(buildConflictingRoutesView(context))
	}
}
