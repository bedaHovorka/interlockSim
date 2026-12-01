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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Issue #974: [DefaultNetworkActuatorPort.releaseRouteDetailed] runs the approach-locked release, so it
 * keeps an occupied or approach-locked block registered (OCCUPIED or RESERVED) and reports it as
 * deferred. Runs against the real [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService]
 * on the `A -- Sem -- B` linear network, where the tail past the semaphore can be freed.
 *
 * Converted by Issue #1460 from the deleted facade's `releaseRoute` test, which ran the same release:
 * the assertions on the kernel state are unchanged; the call now goes through the port, the only
 * release entry left.
 */
@Tag("integration-test")
@DisplayName("Issue #974 — the port's releaseRouteDetailed uses the approach lock")
class NetworkActuatorPortApproachLockReleaseTest : KoinTestBase() {
	@Test
	fun `releaseRouteDetailed keeps an occupied block registered and frees the tail (Issue 974)`() {
		val network = TestTopologies.linearPathWithSemaphoreNetwork()
		val context = network.context.tracked()
		val registry = context.scope.get<PathReservationRegistry>()
		val service = context.getRoutingServices().getPathReservationService()
		val inOuts = context.getInOuts().toList()
		val trainId = "train1"
		val blocks =
			assertReservationSuccess(
				service.reservePath(
					trainId,
					inOuts.single { it.name == "A" },
					inOuts.single { it.name == "B" }
				)
			).reservedBlocks
		val head = blocks.first()
		val tail = blocks.last()
		head.enter(FakeTrackOccupant(trainId))
		network.semaphore.signal = Signal.STOP

		val release = DefaultNetworkActuatorPort(context).releaseRouteDetailed(trainId)

		assertThat(release.anyReleased, "the tail was released").isTrue()
		assertThat(head.getState(), "the occupied head stays OCCUPIED").isEqualTo(TrackFacility.State.OCCUPIED)
		assertThat(registry.getOwner(head), "the occupied head stays registered").isEqualTo(trainId)
		assertThat(registry.getOwner(tail), "the tail is freed").isEqualTo(null)
		assertThat(registry.getBlocks(trainId).toSet(), "only the head is still held").isEqualTo(setOf(head))
	}

	@Test
	fun `releaseRouteDetailed defers the same block the service's detailed release defers (Issue 974)`() {
		val network = TestTopologies.linearPathWithSemaphoreNetwork()
		val context = network.context.tracked()
		val registry = context.scope.get<PathReservationRegistry>()
		val service = context.getRoutingServices().getPathReservationService()
		val inOuts = context.getInOuts().toList()
		val trainId = "train1"
		val blocks =
			assertReservationSuccess(
				service.reservePath(
					trainId,
					inOuts.single { it.name == "A" },
					inOuts.single { it.name == "B" }
				)
			).reservedBlocks
		val head = blocks.first()
		// The deferral below depends on this fixture state; fail loudly if it changes.
		assertThat(network.semaphore.signal.isAllowing(), "the reservation lit the semaphore").isTrue()
		assertThat(head.getState(), "the head is RESERVED before the release").isEqualTo(TrackFacility.State.RESERVED)

		// The reservation lit the semaphore, so the train is committed to the head: the approach
		// lock keeps it; the tail is freed.
		val release = DefaultNetworkActuatorPort(context).releaseRouteDetailed(trainId)

		assertThat(registry.getBlocks(trainId).toSet(), "the approach-locked head stays registered")
			.isEqualTo(setOf(head))
		assertThat(release.deferredBlockIds, "the port reports the head as deferred")
			.isEqualTo(listOf(BlockIdentity.stableBlockId(head)))
		// A repeat through the service finds nothing more to free: the port already did the
		// partial release.
		val repeat = service.releasePathDetailed(trainId)
		assertThat(repeat.released, "nothing left to free").isEmpty()
		assertThat(repeat.deferred.toSet(), "the head is still deferred").isEqualTo(setOf(head))
	}
}
