/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP4.5 (#1471): an over-budget pair is recorded as such, not as "no route".
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The route table records a pair whose bounded search ran over the node budget as
 * [RouteLookup.BudgetExceeded] (the #1463 case), never as [RouteLookup.NoRoute] and never left out
 * (Issue #1471). The default budget is far above every shipped search, so the over-budget path is
 * driven by a navigator with a reduced budget.
 */
class RouteTableBudgetTest : CommonKoinTestBase() {
	private companion object {
		/** Below many Praha searches (3,993 elementary and 13,230 through nodes over 91 and 110 pairs). */
		const val SMALL_BUDGET: Int = 50
	}

	private fun context(xml: String): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }

	@Test
	fun overBudgetPairsAreRecordedAsBudgetExceededNotNoRoute() {
		val ctx = context(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML)
		val table = RouteTableBuilder.build(ctx, DefaultTopologyNavigator(ctx, routeNodeBudget = SMALL_BUDGET))
		val reference = RouteTableBuilder.build(context(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML))

		val overElementary = table.routes.filterValues { it is RouteLookup.BudgetExceeded }
		val overThrough = table.throughRoutes.filterValues { it is RouteLookup.BudgetExceeded }
		assertThat(overElementary, name = "over-budget elementary pairs").isNotEmpty()
		assertThat(overThrough, name = "over-budget through pairs").isNotEmpty()
		for (lookup in overElementary.values + overThrough.values) {
			assertThat(lookup, name = "recorded budget").isEqualTo(RouteLookup.BudgetExceeded(SMALL_BUDGET))
		}

		// No pair is lost: every pair of the full-budget table is still tabled, the over-budget ones
		// as BudgetExceeded and the others with the full-budget answer.
		assertThat(table.throughRoutes.keys, name = "through pairs").isEqualTo(reference.throughRoutes.keys)
		val missing = reference.routes.keys.filter { it !in table.routes }
		assertThat(missing, name = "elementary pairs lost over budget").isEmpty()
		for ((pair, lookup) in table.routes) {
			if (lookup !is RouteLookup.BudgetExceeded) {
				assertThat(lookup, name = "within-budget answer of $pair").isEqualTo(reference.routes[pair])
			}
		}
		for ((pair, lookup) in table.throughRoutes) {
			if (lookup !is RouteLookup.BudgetExceeded) {
				assertThat(lookup, name = "within-budget through answer of $pair").isEqualTo(reference.throughRoutes[pair])
			}
		}
	}

	@Test
	fun defaultBudgetRecordsNoBudgetExceededOnTheShippedNetworks() {
		val networks =
			listOf(NetworkResources.VYHYBNA_XML, NetworkResources.CERVENY_UJEZD_XML, NetworkResources.PRAHA_HLAVNI_NADRAZI_XML)
		for (xml in networks) {
			val table = RouteTableBuilder.build(context(xml))
			val over = (table.routes + table.throughRoutes).values.filterIsInstance<RouteLookup.BudgetExceeded>()
			assertThat(over, name = "$xml over-budget pairs").isEmpty()
		}
	}
}
