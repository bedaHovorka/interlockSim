/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1415: every InOut of the shipped stations starts exactly one elementary route pair.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * On vyhybna, Červený Újezd and Praha (the station variant `ShuntingLoop` carries, Issue #1366), each
 * InOut starts exactly one elementary pair of the route table (Issue #1415, P21 final ruling), and
 * [cz.vutbr.fit.interlockSim.ports.RouteTable.firstOfferedEntryRoute] is the first route of that pair's
 * lookup, in search order. An InOut has one next track section; it has one next semaphore on these
 * shipped stations. Where there are two (the full Praha fixture, `S-Vin-1`) the helper returns `null`.
 */
class RouteTableEntryFromInOutTest : CommonKoinTestBase() {
	@Test
	fun everyInOutStartsExactlyOnePairAndOffersItsFirstRoute() {
		val networks =
			mapOf(
				"vyhybna" to NetworkResources.VYHYBNA_XML,
				"cervenyUjezd" to NetworkResources.CERVENY_UJEZD_XML,
				"prahaStation" to NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML
			)
		for ((label, xml) in networks) {
			val ctx = CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }
			val table = RouteTableBuilder.build(ctx)
			val inOuts = ctx.getInOuts().map { it.name }.filter { it.isNotBlank() }
			assertThat(inOuts, name = "$label InOuts").isNotEmpty()
			for (inOut in inOuts) {
				val pairs = table.pairs.filter { it.fromName == inOut }
				assertThat(pairs.size, name = "$label: elementary pairs from $inOut").isEqualTo(1)
				val lookup = table.lookup(inOut, pairs.single().toName)
				val found = (lookup as? RouteLookup.Found)
				assertThat(found, name = "$label: lookup from $inOut").isNotNull()
				assertThat(table.firstOfferedEntryRoute(inOut), name = "$label: first offered route from $inOut")
					.isEqualTo(found!!.routes.first())
			}
		}
	}

	/**
	 * The full Praha fixture, which no `ShuntingLoop` runs, has an InOut with two next targets
	 * (`S-Vin-1`): there the helper offers no route (fail closed), never one of the two.
	 */
	@Test
	fun anInOutWithTwoPairsOffersNoRoute() {
		val ctx =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML, get()).tracked().also {
				it.getInOuts()
			}
		val table = RouteTableBuilder.build(ctx)

		assertThat(table.pairs.count { it.fromName == "S-Vin-1" }, name = "pairs from S-Vin-1").isEqualTo(2)
		assertThat(table.firstOfferedEntryRoute("S-Vin-1"), name = "first offered route from S-Vin-1").isNull()
	}
}
