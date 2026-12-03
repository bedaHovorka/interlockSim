/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): a registry conflict names the block and its owner.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * A kernel `Conflict` (a block already owned by another train at reservation time) is `CONFLICT` (WAIT):
 * `conflictAt` is the block by its stable block id, the one `RouteRelease.deferredBlockIds` uses, and
 * `blockedBy` its owner. The kernel answers it only on a race, so the port is fed it by a stubbed service.
 */
class ConflictDenialTest : DenialThroughPortTestBase() {
	@Test
	fun theConflictingBlockAndItsOwner() {
		val block = blockBetween("zA", "vA")
		val reservations = mockk<PathReservationService>()
		every { reservations.reservePath("T1", any(), any(), any()) } returns
			PathReservationService.ReservationResult.Conflict(block, "T2")

		val result = port(reservations).requestRoute("T1", "zA", "doB1")

		assertThat(result).isInstanceOf(RouteRequestResult.Conflict::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.CONFLICT)
		assertThat(denial.denialClass).isEqualTo(DenialClass.WAIT)
		assertThat(denial.blockedBy).isEqualTo(listOf("T2"))
		assertThat(denial.conflictAt)
			.isEqualTo(ConflictElement(ConflictKind.BLOCK, BlockIdentity.stableBlockId(block), holder = "T2"))
		assertThat(denial.detail).isEqualTo("Block ${block.name ?: "?"} occupied by train T2")
	}
}
