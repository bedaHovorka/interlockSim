/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP4.5 (#1471): route-table derivation errors name the route table and fail loudly.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.message
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import kotlin.test.Test

/**
 * The shared route walk labels its errors by the table that runs it (the route table must not report
 * itself as the conflict table), a duplicated pair fails the build instead of overwriting the first
 * answer, and a [RouteLookup.Found] is never empty.
 */
class RouteTableDerivationErrorTest {
	private val prefix = RouteDerivation.ROUTE_TABLE.errorPrefix

	@Test
	fun theSharedWalkNamesTheRouteTableInItsErrors() {
		assertThat(prefix, name = "route-table prefix").isEqualTo("Route table derivation error:")

		val unnamed = InOut("", true, Cell.SpatialType.HORIZONTAL)
		assertFailure { ElementaryRouteEnumerator.nameOf(unnamed, RouteDerivation.ROUTE_TABLE) }
			.isInstanceOf<IllegalStateException>()
			.message()
			.isNotNull()
			.startsWith("$prefix separator ")

		val switch = RailSwitch("vX", Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_LEFT_TRUE)
		assertFailure { switchPosition(switch, null, Cell.Segment.D, prefix) }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("$prefix switch vX joins no position from null to D")

		val switches = mutableMapOf("vX" to RailSwitch.Conf.MAIN)
		assertFailure { recordRunningPosition(switches, "vX", RailSwitch.Conf.BRANCH, prefix) { "from S1 to S2" } }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("$prefix the route from S1 to S2 runs over switch vX twice")
	}

	@Test
	fun aDuplicatedPairFailsInsteadOfOverwriting() {
		val map = mutableMapOf<RoutePair, RouteLookup>()
		val pair = RoutePair("zA", "doB1")
		map.putNewPair(pair, RouteLookup.NoRoute, "elementary")

		assertFailure { map.putNewPair(pair, RouteLookup.BudgetExceeded(1), "elementary") }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("$prefix two elementary entries for the pair zA→doB1")
		assertThat(map[pair], name = "first answer kept").isEqualTo(RouteLookup.NoRoute)
	}

	@Test
	fun aFoundLookupIsNeverEmpty() {
		assertFailure { RouteLookup.Found(emptyList()) }
			.isInstanceOf<IllegalArgumentException>()
			.hasMessage("A found route lookup needs at least one route; a pair without a route is NoRoute")
	}
}
