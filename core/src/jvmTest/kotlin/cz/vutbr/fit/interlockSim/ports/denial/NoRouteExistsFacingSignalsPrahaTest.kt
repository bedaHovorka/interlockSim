/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1402: a NO_ROUTE_EXISTS denial names the signals facing the train, on the Praha case.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * Praha `S2 -> S11` is the case of Issue #1402: no switch-legal route (Issue #1385), so the request is
 * `NO_ROUTE_EXISTS`, which carried no recovery hint. The kernel now fills the denial's alternatives
 * with the signals facing the train from `S2` -- the list the Step 1.4 `GeometricallyImpossible`
 * reason names ("faces away ... next signals are ...") and the one the dispatcher's NEXT SECTION line
 * lists for a train at `S2`: `N-Lib-1`. The model-facing detail is unchanged.
 */
@Tag("integration-test")
class NoRouteExistsFacingSignalsPrahaTest : DenialThroughPortTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get())

	override val expectedInOutCount: Int = PRAHA_IN_OUTS

	@Test
	fun aNoRouteDenialFromASemaphoreNamesTheFacingNextSignals() {
		occupy(blockBetween(S2, S5), TRAIN)

		val result = port().requestRoute(TRAIN, S2, S11)

		assertThat(result).isInstanceOf(RouteRequestResult.NoRouteExists::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.NO_ROUTE_EXISTS)
		assertThat(denial.detail, name = "model-facing detail").isEqualTo("No path exists: $S2 → $S11")
		assertThat(denial.alternatives, name = "the signals facing the train from S2").isEqualTo(listOf(N_LIB_1))
	}

	private companion object {
		const val PRAHA_IN_OUTS = 11
		const val TRAIN = "Train #2"
		const val S2 = "S2"
		const val S5 = "S5"
		const val S11 = "S11"
		const val N_LIB_1 = "N-Lib-1"
	}
}
