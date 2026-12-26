/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): a deferred release is a partial act, not a denial.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import org.junit.jupiter.api.Test

/**
 * `RouteRelease.refused` carries a `RELEASE_REFUSED` denial only for a refused release (Issue #1258 sets
 * it). A release that keeps an approach-locked block back is deferred, a partial act (#1463 Q4): it is
 * `deferred` and has no denial. Shape of `NetworkActuatorPortApproachLockReleaseTest`: the reservation
 * lit the semaphore of the `A -- Sem -- B` network, so its head stays approach-locked.
 */
class DeferredReleaseIsNotDenialTest : KoinTestBase() {
	@Test
	fun aDeferredReleaseHasNoDenial() {
		val network = TestTopologies.linearPathWithSemaphoreNetwork()
		val context = network.context.tracked()
		val service = context.getRoutingServices().getPathReservationService()
		val inOuts = context.getInOuts().toList()
		val head =
			assertReservationSuccess(
				service.reservePath("train1", inOuts.single { it.name == "A" }, inOuts.single { it.name == "B" })
			).reservedBlocks
				.first()

		val release = DefaultNetworkActuatorPort(context).releaseRouteDetailed("train1")

		assertThat(release.deferred, name = "deferred").isTrue()
		assertThat(release.deferredBlockIds).isEqualTo(listOf(BlockIdentity.stableBlockId(head)))
		assertThat(release.refused, name = "a deferral is not a denial").isNull()
	}
}
