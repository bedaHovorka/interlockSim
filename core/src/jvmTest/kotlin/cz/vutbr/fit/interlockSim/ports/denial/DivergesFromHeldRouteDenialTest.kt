/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): a divergent request names the held route's end.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import org.junit.jupiter.api.Test

/**
 * The `Issue1066RegressionTest` shape through the port: a train holding `zA -> doB2` asks for `zA -> doB1`,
 * which diverges at `vA`. The denial is `DIVERGES_FROM_HELD_ROUTE` (REPLAN) with `conflictAt` = the held
 * route's end, that end as the one alternative, and the kernel's reason as `detail` (the facade-only
 * "Route already continues toward ..." text is gone).
 */
class DivergesFromHeldRouteDenialTest : DenialThroughPortTestBase() {
	@Test
	fun theHeldTargetIsTheConflictAndTheAlternative() {
		assertThat(port().requestRoute("T1", "zA", "doB2")).isInstanceOf(RouteRequestResult.Reserved::class)

		val result = port().requestRoute("T1", "zA", "doB1")

		assertThat(result).isInstanceOf(RouteRequestResult.DivergesFromHeldRoute::class)
		val diverges = result as RouteRequestResult.DivergesFromHeldRoute
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.DIVERGES_FROM_HELD_ROUTE)
		assertThat(denial.denialClass).isEqualTo(DenialClass.REPLAN)
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ROUTE_END, "doB2"))
		assertThat(denial.alternatives).isEqualTo(listOf("doB2"))
		assertThat(denial.detail, name = "the kernel reason").isEqualTo(diverges.reason)
	}
}
