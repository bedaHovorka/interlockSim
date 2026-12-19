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
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import org.junit.jupiter.api.Test

/**
 * The emergency hold of a train already held (ruling E6 on #1484): the hold becomes `OnRelease`, keeping its signal
 * and its frozen clocks, and is `Held`; a timed hold so upgraded does not end at its time. A second emergency hold of an
 * `OnRelease` hold is `Held` again and changes nothing.
 */
class EmergencyHoldUpgradeTest : EmergencyChannelFixture() {
	@Test
	fun `a timed hold becomes OnRelease and does not end at its time`() {
		route("A", "B")
		assertThat(holdPort.hold(TRAIN, HoldRelease.AtSimTime(10.0))).isEqualTo(HoldOutcome.Accepted)

		assertThat(emergencyHold()).isEqualTo(CommitResult.Held)
		now = 20.0
		holdPort.evaluateHolds()

		assertThat(holdPort.isHeld(TRAIN), name = "held past the timed release").isTrue()
		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
		assertThat(marks.isHeldSignal(signal("zA")), name = "the hold signal stays marked").isTrue()
		assertThat(environment.getRoutingServices().getExpiryClocks().isFrozen(TRAIN), name = "clocks still frozen")
			.isTrue()
	}

	@Test
	fun `a second emergency hold is Held again and changes nothing`() {
		route("A", "B")
		emergencyHold()

		assertThat(emergencyHold()).isEqualTo(CommitResult.Held)
		assertThat(holdPort.isHeld(TRAIN)).isTrue()
	}
}
