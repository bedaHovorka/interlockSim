/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** The rollback finally-guard around a throwing `cancelPathSetup` (Issue #1165 split). */
@Tag("integration-test")
class PathReservationRollbackCleanupOnCancelThrowTest : PathReservationServiceTestBase() {
	@Test
	fun `rollbackUnconfigurableCandidate still unregisters a block from the registry when cancelPathSetup throws`() {
		// Given: a mock block registered to train1, whose cancelPathSetup throws -- the
		// degenerate state the finally-guard defends against (a cancel that fails mid-rollback).
		val mockBlock = mockk<DynamicTrackBlock>(relaxed = true)
		every { mockBlock.reservedFrom } returns inOut1
		every { mockBlock.cancelPathSetup(any()) } throws IllegalStateException("forced rollback failure")
		// registry.registerAtomic's conflict guard reads trainName/occupant; both must read
		// as unowned (null). registry.unregisterBlock's vacancy guard requires FREE + no occupant.
		every { mockBlock.trainName } returns null
		every { mockBlock.getState() } returns TrackFacility.State.FREE
		every { mockBlock.occupant } returns null

		val regResult = registry.registerAtomic("train1", listOf(mockBlock))
		assertThat(regResult).isInstanceOf<PathReservationRegistry.RegistrationResult.Success>()
		assertThat(registry.isRegistered(mockBlock)).isTrue()

		// When: rollback runs and cancelPathSetup throws.
		(service as DefaultPathReservationService).candidateCommitter.rollbackUnconfigurableCandidate(
			trainId = "train1",
			forwardBlocks = listOf(mockBlock),
			switches = emptyList(),
			priorSwitches = emptySet()
		)

		// Then: the block MUST have been unregistered from the registry (finally ran). Before
		// the fix, registry.unregisterBlock was inside the same try as cancelPathSetup, so the
		// throw skipped registry cleanup and leaked a block still registered to the train.
		assertThat(registry.isRegistered(mockBlock)).isFalse()
		assertThat(registry.getOwner(mockBlock)).isNull()
	}

	/**
	 * Converted by Issue #1460 from the deleted facade's fault test
	 * (`cancelFailureKeepsTheStillReservedBlockRegistered`, PR #1115 review): a block whose
	 * `cancelPathSetup` throws stays RESERVED, so the registry, which drops only a FREE block, keeps it
	 * registered to the train. The rollback goes on with the other blocks and leaves that entry for the
	 * train's next release instead of dropping it while the block is still physically reserved.
	 */
	@Test
	fun `a block whose cancel throws stays registered while RESERVED and the other blocks roll back`() {
		val u1 = mockk<DynamicTrackBlock>(relaxed = true)
		var u1State = TrackFacility.State.FREE
		var u1From: DynamicPathSeparator? = null
		every { u1.trainName } returns null
		every { u1.occupant } returns null
		every { u1.getState() } answers { u1State }
		every { u1.reservedFrom } answers { u1From }
		every { u1.setUpPath(any(), any()) } answers {
			u1From = firstArg()
			u1State = TrackFacility.State.RESERVED
		}
		every { u1.cancelPathSetup(any()) } throws IllegalStateException("cancelPathSetup boom")
		val u2 = mockk<DynamicTrackBlock>(relaxed = true)
		every { u2.trainName } returns null
		every { u2.occupant } returns null
		every { u2.getState() } returns TrackFacility.State.FREE
		every { u2.reservedFrom } returns null
		assertThat(registry.registerAtomic("train1", listOf(u1, u2)))
			.isInstanceOf<PathReservationRegistry.RegistrationResult.Success>()
		u1.setUpPath(inOut1, "train1")

		// When: the candidate is rolled back and U1's cancel throws.
		(service as DefaultPathReservationService).candidateCommitter.rollbackUnconfigurableCandidate(
			trainId = "train1",
			forwardBlocks = listOf(u1, u2),
			switches = emptyList(),
			priorSwitches = emptySet()
		)

		// Then: U1 is still RESERVED, so it stays registered to train1; U2 (never reserved) is gone.
		assertThat(u1.getState()).isEqualTo(TrackFacility.State.RESERVED)
		assertThat(registry.getOwner(u1)).isEqualTo("train1")
		assertThat(registry.getOwner(u2)).isNull()
		verify { u1.cancelPathSetup(inOut1) }
	}
}
