/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): a completed search with no path is NO_ROUTE_EXISTS.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import org.junit.jupiter.api.Test

/**
 * On vyhybna `doA1 -> doA2` is a completed switch-constrained search with no route (both signals face
 * B to A on the two parallel tracks). The port answers `NO_ROUTE_EXISTS` (NEVER) with the port's former
 * wording; the alternatives stay empty until Issue #1402 fills them.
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
		assertThat(denial.alternatives, name = "filled by #1402").isEqualTo(emptyList())
	}
}
