/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1469 PR-B): release a route by its id.
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import org.junit.jupiter.api.Test

/**
 * [NetworkActuatorPort.releaseRouteById] through the production port on the two-switch line (Issue #1469
 * PR-B, ruling R3.2): the chain's ids in `R<n>` form, `RELEASE_REFUSED` only for the refused chain, and an
 * unknown or entered route that is no denial and changes nothing.
 *
 * train1 holds R1 = A→s1 (k1), R2 = s1→s3 (k2, k3) and R3 = s3→B (k4..k6), from three `reservePath` commits.
 */
class ReleaseRouteByIdPortTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	private fun port(): DefaultNetworkActuatorPort = DefaultNetworkActuatorPort(simulationContext, service)

	private fun reserveThreeRoutes() {
		val a = inOutNamed("A")
		listOf(findSemaphoreByName("s1"), findSemaphoreByName("s3"), inOutNamed("B")).forEach { target ->
			assertReservationSuccess(service.reservePath(TRAIN, a, target))
		}
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
	}

	private fun enterR1() =
		registry
			.heldRoute(1L)!!
			.blocks
			.single()
			.enter(FakeTrackOccupant(TRAIN))

	@Test
	fun malformedIdIsUnknown() {
		reserveThreeRoutes()
		val aspects = semaphoreAspects()

		listOf("R0", "r1", "R01", "R", "2", "R2x").forEach { id ->
			assertNoChangeAndNoDenial(port().releaseRouteById(id), ReleasedRouteState.UNKNOWN)
		}
		assertThat(semaphoreAspects()).isEqualTo(aspects)
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
		assertFailure { port().releaseRouteById(" ") }.isInstanceOf<IllegalArgumentException>()
	}

	@Test
	fun releasedChainListsItsIds() {
		reserveThreeRoutes()
		enterR1()
		findSemaphoreByName("s1").signal = Signal.STOP

		val release = port().releaseRouteById("R2")

		assertThat(release.routeState).isEqualTo(ReleasedRouteState.LIVE)
		assertThat(release.chainRouteIds).containsExactly("R2", "R3")
		assertThat(release.anyReleased).isTrue()
		assertThat(release.changedState).isTrue()
		assertThat(release.deferredBlockIds).isEmpty()
		assertThat(release.refused).isNull()
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L)
	}

	@Test
	fun refusalCarriesReleaseRefusedDenial() {
		// R1 = A→s1 and a route of train1 over k4 alone that starts at s3: the train's route cannot be cut
		// back to s3 (the shape of RouteChainReleaseTest.untrimmableChainIsRefusedWholeAndChangesNothing).
		assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s1")))
		val k4 = blockBetween("s3", "swY")
		registry.registerAtomic(TRAIN, listOf(k4))
		val id = registry.openRoute(TRAIN, findSemaphoreByName("s3"), inOutNamed("B"), listOf(k4))

		val release = port().releaseRouteById("R$id")

		val denial = release.refused
		assertThat(denial, "the refusal's denial").isNotNull()
		denial!!
		assertThat(denial.code).isEqualTo(DenialCode.RELEASE_REFUSED)
		assertThat(denial.denialClass).isEqualTo(DenialClass.WAIT)
		assertThat(denial.stage).isEqualTo(DenialStage.COMMIT)
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.SIGNAL, "s3"))
		assertThat(denial.detail).isEqualTo(
			"Release of route R$id refused: the route held by '$TRAIN' cannot be cut back to s3; nothing changed"
		)
		assertThat(release.routeState).isEqualTo(ReleasedRouteState.LIVE)
		assertThat(release.chainRouteIds).containsExactly("R$id")
		assertThat(release.changedState, "a refusal changes nothing").isFalse()
		assertThat(release.deferredBlockIds).containsExactly(BlockIdentity.stableBlockId(k4))
	}

	@Test
	fun deferralIsNotARefusal() {
		reserveThreeRoutes()
		enterR1()
		assertThat(findSemaphoreByName("s1").signal.isAllowing(), "s1 after R2").isTrue()

		val release = port().releaseRouteById("R2")

		assertThat(release.routeState).isEqualTo(ReleasedRouteState.LIVE)
		assertThat(release.deferred, "the chain is kept").isTrue()
		assertThat(release.anyReleased).isTrue()
		assertThat(release.changedState, "its signals went to STOP").isTrue()
		assertThat(release.refused, "a deferral is not a denial").isNull()
		assertThat(release.chainRouteIds).containsExactly("R2", "R3")
	}

	@Test
	fun unknownAndEnteredAreNotDenials() {
		reserveThreeRoutes()
		val aspects = semaphoreAspects()
		assertNoChangeAndNoDenial(port().releaseRouteById("R99"), ReleasedRouteState.UNKNOWN)

		enterR1()
		val entered = port().releaseRouteById("R1")

		assertNoChangeAndNoDenial(entered, ReleasedRouteState.ENTERED)
		assertThat(entered.chainRouteIds).containsExactly("R1", "R2", "R3")
		assertThat(semaphoreAspects()).isEqualTo(aspects)
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
	}

	@Test
	fun defaultPortMethodThrows() {
		val bare =
			object : NetworkActuatorPort {
				override fun requestRoute(
					trainName: String,
					fromEndpointName: String,
					toEndpointName: String,
					recheck: RouteRecheck?
				): RouteRequestResult = error("not used")

				override fun releaseRoute(trainName: String): Boolean = error("not used")

				override fun setSwitchPosition(
					switchName: String,
					position: RailSwitch.Conf
				): Boolean = error("not used")

				override fun setSignalAspect(
					semaphoreName: String,
					signal: Signal,
					trainName: String?
				): Boolean = error("not used")
			}

		assertFailure { bare.releaseRouteById("R1") }
			.isInstanceOf<UnsupportedOperationException>()
			.hasMessage("releaseRouteById is not supported by this port")
	}

	private fun assertNoChangeAndNoDenial(
		release: RouteRelease,
		state: ReleasedRouteState
	) {
		assertThat(release.routeState).isEqualTo(state)
		assertThat(release.anyReleased).isFalse()
		assertThat(release.changedState).isFalse()
		assertThat(release.refused).isNull()
		assertThat(release.deferredBlockIds).isEmpty()
		if (state == ReleasedRouteState.UNKNOWN) assertThat(release.chainRouteIds).isEmpty()
	}

	private companion object {
		const val TRAIN = "train1"
	}
}
