/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.11 (Issue #1675): the stall deferral at the wiring of the examples.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.containsAtLeast
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The stall deferral of Issues #1675 and #1976 at the wiring: every example with a [ShuntingLoop] has a dispatcher that
 * sets routes, so it arms the deferral, whatever its traffic plans. Contexts are built, never run. The layout from a
 * file without a dispatcher is in `FileRunWiringIntegrationTest`.
 */
@DisplayName("Stall deferral wiring (#1675, #1976): armed in every example with a dispatcher")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PrahaStallDeferralWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `every example with a shunting loop arms the deferral`() {
		val registry = get<ExampleRegistry>().examples
		val armed =
			registry.keys
				.associateWith { example ->
					createExampleContextFromMap(registry, get<SimulationContextFactory>(), example).use {
						(it.mainProcess as? ShuntingLoop)?.isStallDeferralArmed
					}
				}.filterValues { it != null }

		assertThat(armed.filterValues { it == false }.keys, name = "examples without the deferral").isEmpty()
		assertThat(armed.keys, name = "examples with a shunting loop").containsAtLeast(
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.SHUNTING_LOOP_AI,
			ExampleNames.SHUNTING_LOOP_SYNC,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.CERVENY_UJEZD_SYNC,
			ExampleNames.PRAHA_HLAVNI_NADRAZI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
		)
	}
}
