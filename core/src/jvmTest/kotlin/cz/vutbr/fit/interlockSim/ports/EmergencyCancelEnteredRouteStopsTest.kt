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
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.Test

/**
 * `EmergencyCancelEnteredRouteStopsTest` (command-model ADR part 2 §2.6; cases E1, E3 and E4 of the #1484 ruling): an
 * emergency cancel of a route its train has entered puts the next signal ahead of the train to STOP and latches it;
 * the release half is refused `RELEASE_REFUSED` (COMMIT, WAIT), and every block of the route ahead of the train stays
 * reserved. With no signal left ahead nothing changes and the code is `DROPPED_INVALID` (NEVER), with its own detail.
 * A freed or unknown id is `DROPPED_INVALID` too.
 */
class EmergencyCancelEnteredRouteStopsTest : EmergencyChannelFixture() {
	@Test
	fun `the next signal ahead goes to STOP, latched, the release is refused and the blocks ahead stay reserved`() {
		val (routeId, blocks) = route("A", "B")
		stand(blocks.first())
		assertThat(
			EnvEmergencyWorld(
				simulationContext,
				EnvHoldWorld(environment, {
					emptyList()
				}, actuator)
			).route(routeId)?.entered
		).isEqualTo(true)
		assertThat(signal("zA").signal.isAllowing(), name = "zA cleared by the route").isTrue()

		val result = emergencyCancel(routeId)

		assertThat(result).isInstanceOf<CommitResult.EmergencyStopped>()
		val stopped = result as CommitResult.EmergencyStopped
		assertThat(stopped.signal).isEqualTo("zA")
		assertThat(stopped.releaseDenial.code).isEqualTo(DenialCode.RELEASE_REFUSED)
		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
		assertThat(marks.isEmergencyStopped(signal("zA"))).isTrue()
		assertThat(ownedByTrain(blocks), name = "every block of the route still the train's").isTrue()
	}

	@Test
	fun `an entered route with no signal left ahead changes nothing and is refused DROPPED_INVALID with its own detail`() {
		val (routeId, blocks) = route("A", "B")
		stand(blocks.first())
		signalAhead = null

		val result = emergencyCancel(routeId)

		val denial = (result as CommitResult.Refused).denial
		assertThat(denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(denial.detail).isEqualTo("No signal left ahead of train T1; nothing changed")
		assertThat(signal("zA").signal.isAllowing(), name = "zA untouched").isTrue()
		assertThat(marks.isEmergencyStopped(signal("zA"))).isFalse()
		assertThat(ownedByTrain(blocks)).isTrue()
	}

	@Test
	fun `a route id that is not live is refused DROPPED_INVALID`() {
		val denial = (emergencyCancel("R99") as CommitResult.Refused).denial

		assertThat(denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(denial.detail).isEqualTo("Route R99 is not live; nothing changed")
	}
}
