/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isCloseTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * ADR C4 (Issue #1618): a rate change is settled in a `finally`. A latency source that throws leaves the rate at its
 * last clamped value, never zero, and the run goes on.
 */
@DisplayName("PacingRateRestoredInFinally (ADR C4; Issue #1618)")
class PacingRateRestoredInFinallyTest {
	@Test
	fun `a throwing latency source leaves the rate at its last clamped value`() {
		var throwing = false
		val pacing =
			DispatcherPacing(
				p95Seconds = { if (throwing) error("the latency source died") else 7.5 },
				minimumSpeed = 0.1
			)
		val delegate = RecordingPacedDelegate(userSpeed = 1.0)
		val controller = PacingSimulationController(delegate, delegate, pacing)
		controller.throttle(2.0)
		assertThat(pacing.pacedRate).isNotNull().isCloseTo(0.4, 1e-9)

		throwing = true
		repeat(3) { controller.throttle(2.0) }

		assertThat(pacing.pacedRate).isNotNull().isCloseTo(0.4, 1e-9)
		assertThat(delegate.ratedThrottles.last().second).isCloseTo(0.4, 1e-9)
	}

	@Test
	fun `a source that throws from the first read paces nothing below the user's speed`() {
		val pacing = DispatcherPacing(p95Seconds = { error("never worked") }, minimumSpeed = 0.1)
		val delegate = RecordingPacedDelegate(userSpeed = 0.5)
		PacingSimulationController(delegate, delegate, pacing).throttle(2.0)

		assertThat(delegate.ratedThrottles.single().second).isCloseTo(0.5, 1e-9)
		assertThat(pacing.pacedRate).isNull()
	}
}
