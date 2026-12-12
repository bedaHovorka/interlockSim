/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): a completed search with no path is NO_ROUTE_EXISTS.
 * Issue #1402: for a semaphore origin it names the signals facing the train.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * On vyhybna `doA1 -> doA2` is a completed switch-constrained search with no route (both signals face
 * B to A on the two parallel tracks). The port answers `NO_ROUTE_EXISTS` (NEVER) with the port's former
 * wording. Since Issue #1402 the alternatives are the separators facing the train from the semaphore
 * origin (the same list as the `ROUTE_SEARCH_INCONCLUSIVE` alternatives): from `doA1` that is the exit
 * `A`. An InOut origin has none.
 */
class NoRouteExistsDenialTest : DenialThroughPortTestBase() {
	@Test
	fun aCompletedSearchWithoutAPathIsNoRouteExists() {
		val result = port().requestRoute("T1", "doA1", "doA2")

		assertThat(result).isInstanceOf(RouteRequestResult.NoRouteExists::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.NO_ROUTE_EXISTS)
		assertThat(denial.denialClass).isEqualTo(DenialClass.NEVER)
		assertThat(denial.detail).isEqualTo("No path exists: doA1 → doA2")
		assertThat(denial.alternatives, name = "the separators facing the train from doA1").isEqualTo(listOf("A"))
	}

	@Test
	fun anInOutOriginWithoutAPathHasNoAlternatives() {
		// Two unconnected tracks `A1 - B1` and `A2 - B2`: no route leads from A1 to B2.
		val ctx = CommonTestFixtures.parseSimulationContext(NetworkResources.TWO_TRACKS_PARALLEL_XML, get()).tracked()
		val actuator = DefaultNetworkActuatorPort(ctx, ctx.getRoutingServices().getPathReservationService())

		val result = actuator.requestRoute("T1", "A1", "B2")

		assertThat(result).isInstanceOf(RouteRequestResult.NoRouteExists::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.NO_ROUTE_EXISTS)
		assertThat(denial.alternatives, name = "an InOut origin has no facing signals").isEqualTo(emptyList())
	}
}
