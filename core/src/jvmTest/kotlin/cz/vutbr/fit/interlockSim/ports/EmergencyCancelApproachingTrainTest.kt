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
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import org.junit.jupiter.api.Test

/**
 * An emergency cancel with a train approaching (Issue #1484; ADR part 2 §2.6, case E2 of the ruling): the route is not
 * entered, so its start signal goes to STOP first, latched, and then the chain cancel runs. The release keeps the
 * occupied section and the approach-locked one reserved: the train standing on `A - zA` may be committed to the first
 * block behind `zA`, whose proceed aspect it had.
 */
class EmergencyCancelApproachingTrainTest : EmergencyChannelFixture() {
	@Test
	fun `the start signal goes to STOP and the occupied and approach-locked sections stay reserved`() {
		val (_, approach) = route("A", "zA")
		stand(approach.single())
		val (routeId, continuation) = route("zA", "B")
		assertThat(signal("zA").signal.isAllowing(), name = "zA cleared for the continuation").isTrue()

		val result = emergencyCancel(routeId)

		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
		assertThat(marks.isEmergencyStopped(signal("zA"))).isTrue()
		assertThat(result).isInstanceOf<CommitResult.RouteReleased>()
		val release = (result as CommitResult.RouteReleased).release
		assertThat(release.deferredBlockIds, name = "approach-locked sections kept").isNotEmpty()
		assertThat(approach.single().getState(), name = "the occupied section").isEqualTo(TrackFacility.State.OCCUPIED)
		assertThat(registry.getOwner(approach.single())).isEqualTo(TRAIN)
		assertThat(registry.getOwner(continuation.first()), name = "the approach-locked first section").isEqualTo(TRAIN)
	}
}
