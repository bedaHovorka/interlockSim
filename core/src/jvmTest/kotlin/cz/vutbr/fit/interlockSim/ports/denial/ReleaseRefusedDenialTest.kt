/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1258): tell a refused route release apart from a deferred one.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.releaseRefusedDenial
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import org.junit.jupiter.api.Test

/**
 * The three rows of the #1258 table, through the production port
 * ([DefaultNetworkActuatorPort.releaseRouteDetailed]) on the two-switch line (the fixture of
 * `RouteReleaserPartialReleaseTest`): only the #1242 refusal carries a `RELEASE_REFUSED` denial in
 * [RouteRelease.refused]; an approach-lock deferral and a partial release are partial acts with none
 * (#1463 Q4). The fourth row pins the other #1242 half end to end, on the same fixture and port: a
 * refusal whose occupied head ends at the rear-facing semaphore s5 names that signal -- the kernel row
 * of the semaphore boundary, whose two denial shapes alone are pinned at mapping level in
 * [releaseRefusedDenial]'s mapping row below.
 */
class ReleaseRefusedDenialTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	private fun release(): RouteRelease =
		DefaultNetworkActuatorPort(simulationContext, service).releaseRouteDetailed("train1")

	@Test
	fun `row 1 - a refused release carries RELEASE_REFUSED at the switch the occupied head ends at`() {
		val blocks = reserveRouteAToB()
		val occupant = FakeTrackOccupant("train1")
		blocks.take(2).forEach { it.enter(occupant) }

		listOf(release(), release()).forEach { release ->
			val denial = release.refused
			assertThat(denial, "the refusal's denial").isNotNull()
			denial!!
			assertThat(denial.code).isEqualTo(DenialCode.RELEASE_REFUSED)
			assertThat(denial.denialClass).isEqualTo(DenialClass.WAIT)
			assertThat(denial.conflictAt, "the cut point").isEqualTo(ConflictElement(ConflictKind.SWITCH, "swX"))
			assertThat(denial.detail).contains("clears only when the train moves")
			assertThat(denial.blockedBy, "no other train holds it back").isEmpty()
			assertThat(release.changedState, "a refusal changes nothing").isFalse()
			assertThat(release.deferredBlockIds, "the whole route is kept")
				.isEqualTo(blocks.map { BlockIdentity.stableBlockId(it) })
		}
	}

	@Test
	fun `row 2 - an approach-lock deferral that cannot cut yet carries no denial`() {
		val blocks = reserveRouteAToB()
		blocks.first().enter(FakeTrackOccupant("train1"))

		val release = release()

		assertThat(release.deferred, "the deferral keeps blocks").isTrue()
		assertThat(release.changedState, "the deferral set signals to STOP").isTrue()
		assertThat(release.refused, "a deferral is not a denial").isNull()
	}

	@Test
	fun `row 3 - a partial release carries no denial`() {
		val blocks = reserveRouteAToB()
		val occupant = FakeTrackOccupant("train1")
		blocks.take(3).forEach { it.enter(occupant) }
		findSemaphoreByName("s3").signal = Signal.STOP

		val release = release()

		assertThat(release.deferredBlockIds, "the kept head")
			.isEqualTo(blocks.take(3).map { BlockIdentity.stableBlockId(it) })
		assertThat(release.refused, "a partial release is not a denial").isNull()
	}

	@Test
	fun `a refusal whose occupied head ends at a rear-facing semaphore names that signal end to end`() {
		val blocks = reserveRouteAToB()
		val occupant = FakeTrackOccupant("train1")
		blocks.take(5).forEach { it.enter(occupant) }
		// s5's west face is toward the A→B train, so the PathInfo cannot end at it and the tail-boundary
		// cut is refused; the STOP here only closes k6's approach lock, exactly as row 3's s3 STOP does.
		findSemaphoreByName("s5").signal = Signal.STOP

		val release = release()

		val denial = release.refused
		assertThat(denial, "the refusal's denial").isNotNull()
		denial!!
		assertThat(denial.code).isEqualTo(DenialCode.RELEASE_REFUSED)
		assertThat(denial.denialClass).isEqualTo(DenialClass.WAIT)
		assertThat(denial.conflictAt, "the cut point").isEqualTo(ConflictElement(ConflictKind.SIGNAL, "s5"))
		assertThat(denial.detail).contains("clears only when the train moves")
		assertThat(denial.blockedBy, "no other train holds it back").isEmpty()
		assertThat(release.changedState, "a refusal changes nothing").isFalse()
		assertThat(release.deferredBlockIds, "the whole route is kept")
			.isEqualTo(blocks.map { BlockIdentity.stableBlockId(it) })
	}

	@Test
	fun `a refusal at a rear-facing semaphore names a signal, and an unknown cut point names nothing`() {
		assertThat(releaseRefusedDenial("train1", findSemaphoreByName("s3")).conflictAt)
			.isEqualTo(ConflictElement(ConflictKind.SIGNAL, "s3"))
		val unknown = releaseRefusedDenial("train1", null)
		assertThat(unknown.conflictAt, "no cut point").isNull()
		assertThat(unknown.detail).contains("clears only when the train moves")
	}

	/** Reserves the route A→B on the two-switch line for train1: the six blocks k1..k6. */
	private fun reserveRouteAToB(): List<DynamicTrackBlock> =
		assertReservationSuccess(service.reservePath("train1", inOutNamed("A"), inOutNamed("B"))).reservedBlocks
}
