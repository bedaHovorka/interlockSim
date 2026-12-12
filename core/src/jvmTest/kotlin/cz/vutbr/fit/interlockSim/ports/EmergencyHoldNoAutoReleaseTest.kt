/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import org.junit.jupiter.api.Test

/**
 * `EmergencyHoldNoAutoReleaseTest` (command-model ADR part 2 §2.5-§2.6, Issue #1484): an `EmergencyHold` of
 * `EMERGENCY_SYSTEM` is `Hold(train, OnRelease)`. It puts the hold signal to STOP and never ends by itself, however
 * long it stands; only a `release_hold` outside the channel ends it.
 */
class EmergencyHoldNoAutoReleaseTest : EmergencyChannelFixture() {
	@Test
	fun `an emergency hold stands until a release_hold ends it`() {
		route("A", "B")

		assertThat(emergencyHold()).isEqualTo(CommitResult.Held)
		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
		listOf(10.0, 1_000.0, 100_000.0).forEach {
			now = it
			holdPort.evaluateHolds()
		}
		assertThat(holdPort.isHeld(TRAIN), name = "held after any time").isTrue()

		holdPort.releaseHold(TRAIN)

		assertThat(holdPort.isHeld(TRAIN)).isFalse()
	}
}
