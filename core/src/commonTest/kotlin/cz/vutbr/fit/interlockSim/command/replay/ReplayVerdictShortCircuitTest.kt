/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isInstanceOf
import assertk.assertions.isSameInstanceAs
import kotlin.test.Test

/**
 * The replay verdict short-circuits on its failure (Issue #1576 review pin): a failure the feeder reported is
 * the verdict before any comparison runs, so byte-equal railway outcomes still give [ReplayVerdict.Failed] -
 * the replay exits 4 and nothing pretends the outcomes agreed.
 *
 * @since Issue #1576
 */
class ReplayVerdictShortCircuitTest {
	@Test
	fun `a failure is the verdict even when the outcomes are byte-equal`() {
		val empty = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
		val failure = ReplayFailure.MissingSnapshot(cycleId = 1L, snapshotTick = 3L, drainTick = 1L, keptTicks = listOf(0L))

		val verdict = ReplayVerdict.of(recorded = empty, replayed = empty, failure = failure)

		assertThat(verdict, name = "the verdict of a failed replay").isInstanceOf(ReplayVerdict.Failed::class)
		assertThat((verdict as ReplayVerdict.Failed).failure).isSameInstanceAs(failure)
	}
}
