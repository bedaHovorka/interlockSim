/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.domain.SERVICE_BRAKING_DECELERATION_MPS2
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.Test

/**
 * `EmergencyLatencyBudgetTripwireTest` (the #1450 ruling and its KTL finding 4; Issue #1484): a tripwire, it changes
 * no verdict. The accepted emergency latency of one control step rests on the control step (2.0 simulated s), the
 * service braking deceleration (3.0 m/s²) and the maximum line speeds of the two stations, read from their XML, not
 * hard-coded: 24.0 m/s on Červený Újezd and 40.0 m/s on the Praha hl.n. north approach. A change of any of them
 * fails here and points to the #1450 ruling and the B1 tripwire of #1486 (the ideal-stop invariant): revisit the
 * latency bound before changing the pin. (The owner notes that the Pendolino runs about 55.6 m/s, 200 km/h, through
 * Červený Újezd; the XML does not model that, and raising it would trip this test, as intended.)
 */
class EmergencyLatencyBudgetTripwireTest {
	private val resources =
		SourceScan.directory(
			"src/commonMain/resources/cz/vutbr/fit/interlockSim/resource",
			"core/src/commonMain/resources/cz/vutbr/fit/interlockSim/resource"
		)

	private fun maxLineSpeedOf(file: String): Double =
		SPEED
			.findAll(resources.resolve(file).readText())
			.map { it.groupValues[1].toDouble() }
			.maxOrNull() ?: error("$file has no maxSpeedfrom/maxSpeedto attribute")

	@Test
	fun `the control step, the braking deceleration and the line speeds are those the latency ruling assumed`() {
		val reason = "see the #1450 ruling and the B1 tripwire of #1486 before changing this pin"
		assertThat(ReplayHeader.CONTROL_STEP_SIM_SECONDS, name = "control step, $reason").isEqualTo(2.0)
		assertThat(SERVICE_BRAKING_DECELERATION_MPS2, name = "service braking, $reason").isEqualTo(3.0)
		assertThat(maxLineSpeedOf("cerveny_ujezd.xml"), name = "Červený Újezd line speed, $reason").isEqualTo(24.0)
		assertThat(maxLineSpeedOf("praha-hlavni-nadrazi-station.xml"), name = "Praha line speed, $reason").isEqualTo(40.0)
	}

	private companion object {
		val SPEED = Regex("maxSpeed(?:from|to)=\"([0-9.]+)\"")
	}
}
