/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1415: the first offered route of a queued train's entry InOut, from the route table.
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import kotlin.test.Test

/**
 * [RouteTable.firstOfferedEntryRoute] (Issue #1415, P21 final ruling): the route is the first entry,
 * in search order, of the one elementary pair that starts at the entry InOut; any other shape fails
 * closed with `null`. Hand-built tables; the real networks are in `RouteTableEntryFromInOutTest`.
 */
class RouteTableFirstOfferedEntryRouteTest {
	private fun entry(
		from: String,
		to: String,
		vararg sections: String
	): RouteTableEntry =
		RouteTableEntry(
			fromName = from,
			toName = to,
			routeKey = "$from-$to-${sections.joinToString("-")}",
			sectionIds = sections.toList(),
			sectionCosts = emptyList(),
			switchSettings = emptyList(),
			signalNames = emptyList(),
			stationTrackName = null
		)

	private fun table(vararg routes: Pair<RoutePair, RouteLookup>): RouteTable = RouteTable(mapOf(*routes), emptyMap())

	@Test
	fun theFirstRouteInSearchOrderOfTheOnePairIsOffered() {
		val first = entry("E", "S1", "k1", "k2")
		val second = entry("E", "S1", "k1", "k3")
		val table =
			table(
				RoutePair("E", "S1") to RouteLookup.Found(listOf(first, second)),
				RoutePair("S1", "X") to RouteLookup.Found(listOf(entry("S1", "X", "k4")))
			)

		assertThat(table.firstOfferedEntryRoute("E")).isEqualTo(first)
	}

	@Test
	fun noPairFromTheEntryFailsClosed() {
		val table = table(RoutePair("S1", "X") to RouteLookup.Found(listOf(entry("S1", "X", "k4"))))

		assertThat(table.firstOfferedEntryRoute("E")).isNull()
	}

	@Test
	fun twoPairsFromTheEntryFailClosed() {
		val table =
			table(
				RoutePair("E", "S1") to RouteLookup.Found(listOf(entry("E", "S1", "k1"))),
				RoutePair("E", "S2") to RouteLookup.Found(listOf(entry("E", "S2", "k2")))
			)

		assertThat(table.firstOfferedEntryRoute("E")).isNull()
	}

	@Test
	fun aPairWithoutAFoundLookupFailsClosed() {
		assertThat(table(RoutePair("E", "S1") to RouteLookup.BudgetExceeded(50)).firstOfferedEntryRoute("E")).isNull()
		assertThat(table(RoutePair("E", "S1") to RouteLookup.NoRoute).firstOfferedEntryRoute("E")).isNull()
	}

	@Test
	fun aBlankEntryAndTheEmptyTableFailClosed() {
		val table = table(RoutePair("", "S1") to RouteLookup.Found(listOf(entry("", "S1", "k1"))))

		assertThat(table.firstOfferedEntryRoute("")).isNull()
		assertThat(table.firstOfferedEntryRoute(" ")).isNull()
		assertThat(RouteTable.EMPTY.firstOfferedEntryRoute("E")).isNull()
	}
}
