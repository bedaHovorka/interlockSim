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
import assertk.assertions.containsExactly
import assertk.assertions.isCloseTo
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * ADR R5 and C1 (Issue #1618): the pacing controller never waits for a command, a cycle or a snapshot and never
 * pauses. A latency source that never publishes leaves the rate at least at the minimum.
 */
@DisplayName("PacingControllerNeverBlocks (ADR R5, C1; Issue #1618)")
class PacingControllerNeverBlocksTest {
	@Test
	fun `a source that never publishes keeps the rate at least at the minimum and the controller makes no pause call`() {
		val delegate = RecordingPacedDelegate(userSpeed = 1.0)
		val controller = PacingSimulationController(delegate, delegate, DispatcherPacing({ null }, minimumSpeed = 0.1))

		repeat(5) { controller.throttle(2.0) }
		delegate.userSpeed = 0.1
		repeat(5) { controller.throttle(2.0) }

		// No published latency paces nothing below the user's speed. Both user speeds here are at least the minimum, so
		// the applied rate is too; a user's speed below the minimum would be applied as it is.
		assertThat(delegate.ratedThrottles.map { it.second }.distinct()).containsExactly(1.0, 0.1)
		delegate.ratedThrottles.forEach { (_, rate) -> assertThat(rate).isGreaterThanOrEqualTo(0.1) }
		assertThat(delegate.pauseCalls, name = "pause calls on the controller path").isEmpty()
	}

	@Test
	fun `one throttle only - every paced throttle goes through the rate throttle once and never through the plain one`() {
		val delegate = RecordingPacedDelegate(userSpeed = 2.0)
		val controller = PacingSimulationController(delegate, delegate, DispatcherPacing({ 7.5 }, minimumSpeed = 0.1))

		controller.throttle(2.0)
		controller.throttle(0.5)

		assertThat(delegate.ratedThrottles).containsExactly(2.0 to 0.4, 0.5 to 0.4)
		assertThat(delegate.plainThrottles).isEmpty()
	}

	@Test
	fun `the user's speed stays the delegate's and the watchdog budget uses the minimum speed`() {
		val delegate = RecordingPacedDelegate(userSpeed = 1.0)
		val controller = PacingSimulationController(delegate, delegate, DispatcherPacing({ 7.5 }, minimumSpeed = 0.2))
		controller.throttle(2.0)

		delegate.userSpeed = 3.0
		assertThat(controller.currentSpeedMultiplier()).isEqualTo(3.0)
		assertThat(controller.watchdogPace()).isCloseTo(5.0, 1e-9)
	}
}
