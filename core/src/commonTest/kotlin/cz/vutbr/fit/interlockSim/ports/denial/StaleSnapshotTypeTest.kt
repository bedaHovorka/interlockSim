/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): the type half of STALE_SNAPSHOT; #1480 raises it at the drain.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import kotlin.test.Test

/**
 * [Denial.Stale] carries the snapshot tick N, the drain tick D and the bound K of a refused batch
 * (ADR part 1: refused when D - N > K). The type only accepts a refusal that its own numbers justify.
 */
class StaleSnapshotTypeTest {
	@Test
	fun aStaleDenialCarriesNDAndK() {
		val denial = Denial.Stale(DenialCode.STALE_SNAPSHOT, "snapshot 3 ticks old", n = 10, d = 13, k = 2)

		assertThat(denial.n).isEqualTo(10L)
		assertThat(denial.d).isEqualTo(13L)
		assertThat(denial.k).isEqualTo(2)
		assertThat(denial.denialClass).isEqualTo(DenialClass.REPLAN)
		assertThat(denial.stage).isEqualTo(DenialStage.COMMIT)
		assertThat(denial.blockedBy, name = "blockedBy").isEqualTo(emptyList())
		assertThat(denial.conflictAt, name = "conflictAt").isEqualTo(null)
	}

	@Test
	fun aDrainWithinTheBoundIsNotStale() {
		assertFailure { Denial.Stale(DenialCode.STALE_SNAPSHOT, "d", n = 10, d = 12, k = 2) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun aNegativeBoundIsRejected() {
		assertFailure { Denial.Stale(DenialCode.STALE_SNAPSHOT, "d", n = 10, d = 20, k = -1) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun onlyTheStaleCodeIsAccepted() {
		assertFailure { Denial.Stale(DenialCode.PRECONDITION_CHANGED, "d", n = 10, d = 13, k = 2) }
			.isInstanceOf(IllegalArgumentException::class)
	}
}
