/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): test (b), seeded routing-thread delays, each recording replays equal.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Test

/**
 * Test (b) of Issue #1482: 10 `shuntingLoop` runs of the LLM arm's routed path, each with seeded random delays on
 * the routing thread. Before it posts a batch translated at N, the routing thread waits until the simulation has
 * published tick N + m, m drawn from 0..K+1 by the run's seed, so D moves by 0 to more than K control steps and
 * some batches are refused `STALE_SNAPSHOT`. Each recording is replayed with no dispatcher thread and no routing
 * thread, and equals its own recording.
 *
 * The test asserts no wall-clock value and never sleeps. The runs are paced in lock-step ([RoutedLockStep]): the
 * routing thread holds a batch on a condition the simulation thread signals at each published tick, and the
 * simulation thread waits until the routing thread is quiet before it drains, so a batch held for m ≥ 1 steps drains
 * at exactly D = N + m and the seeds alone decide which batches are stale, on every machine.
 */
class RoutedRecordReplayDelayTest : DispatcherKoinTestBase() {
	private val runs = RoutedReplayRuns()

	@Test
	fun `ten recordings with seeded routing delays each replay equal to their own recording`() {
		val recordings = (1..RECORDINGS).map { seed -> runs.recordWithDelays(seed.toLong()) }

		recordings.forEachIndexed { index, recording ->
			val verdict = runs.replay(recording)

			assertThat(verdict, name = "recording ${index + 1}: ${verdict.message}").isInstanceOf(ReplayVerdict.Equal::class)
		}
		val lags = recordings.flatMap { recording -> recording.commands.map { it.drainLagFromSnapshot } }
		assertThat(lags, name = "recorded commands").isNotEmpty()
		assertThat(lags.min(), name = "smallest D - N").isLessThanOrEqualTo(1L)
		assertThat(lags.max(), name = "largest D - N").isGreaterThan(LowLevelDrain.STALENESS_BOUND_STEPS.toLong())
		assertThat(recordings.flatMap { it.commands.map { command -> command.result } }, name = "results")
			.contains("STALE_SNAPSHOT")
	}

	private companion object {
		const val RECORDINGS = 10
	}
}
