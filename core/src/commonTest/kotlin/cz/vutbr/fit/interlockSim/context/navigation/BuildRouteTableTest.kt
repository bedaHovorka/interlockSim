/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Issue #1588 (PR 1): the public entry [buildRouteTable] is the internal [RouteTableBuilder] with the context's own
 * navigator and the `Station` platform-track names, on the networks the examples run on.
 */
class BuildRouteTableTest : CommonKoinTestBase() {
	@Test
	fun thePublicEntryEqualsTheBuilderWithItsDefaults() {
		for (xml in listOf(NetworkResources.VYHYBNA_XML, NetworkResources.CERVENY_UJEZD_XML)) {
			val context = CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }

			val table = buildRouteTable(context)

			assertThat(table.pairs, name = "elementary pairs").isNotEmpty()
			assertThat(table).isEqualTo(RouteTableBuilder.build(context))
		}
	}
}
