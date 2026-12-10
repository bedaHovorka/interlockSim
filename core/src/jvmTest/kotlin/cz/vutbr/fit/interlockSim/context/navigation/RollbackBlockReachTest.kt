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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test
import kotlin.reflect.KClass
import kotlin.reflect.KVisibility
import kotlin.reflect.full.allSupertypes

/**
 * Visibility tripwire of Issue #1546: the kernel rollback step of [DefaultPathReservationService] is not
 * reachable from outside `:core`, the same way Issue #1460 closed the run-end flush.
 *
 * A rollback publishes no release event and resets no signal, so a call outside the reservation
 * transaction would free a block that was announced as reserved (Issue #1081). An override of a member
 * of the `internal` [BlockRollbackStep] would stay public in the public service class, and a cast would
 * reach it from any module. The service holds the step as the internal
 * [DefaultPathReservationService.blockRollbackStep] instead.
 *
 * Three checks:
 * 1. [DefaultPathReservationService] has no public `rollbackBlock` member.
 * 2. [BlockRollbackStep] is `internal`.
 * 3. No supertype of [DefaultPathReservationService] is `internal`: implementing one would bring back
 *    the same leak for its members.
 *
 * It is check 3, not check 1, that catches the exact Issue #1546 regression: a re-implementation
 * reads INTERNAL under kotlin-reflect (an override inherits the base's visibility), so only the
 * internal supertype fails. Do not simplify check 3 away as redundant with check 1.
 */
class RollbackBlockReachTest {
	@Test
	fun `the service class has no public rollbackBlock member`() {
		val publicRollback =
			DefaultPathReservationService::class.members.filter {
				it.name == ROLLBACK && it.visibility == KVisibility.PUBLIC
			}

		assertThat(publicRollback.map { it.name }).isEmpty()
	}

	@Test
	fun `the kernel-side rollback interface is internal to core`() {
		assertThat(BlockRollbackStep::class.visibility).isEqualTo(KVisibility.INTERNAL)
	}

	@Test
	fun `the service class implements no internal interface`() {
		val internalSupertypes =
			DefaultPathReservationService::class
				.allSupertypes
				.mapNotNull { it.classifier as? KClass<*> }
				.filter { it.visibility != KVisibility.PUBLIC }

		assertThat(internalSupertypes.map { it.simpleName }).isEmpty()
	}

	private companion object {
		const val ROLLBACK = "rollbackBlock"
	}
}
