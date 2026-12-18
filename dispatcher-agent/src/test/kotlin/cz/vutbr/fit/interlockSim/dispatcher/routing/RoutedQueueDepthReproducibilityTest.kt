/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherQueueGauge
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The queue figures of a lock-stepped routed run (Issue #1624, ruling tests 5 and 6): the low-level figures are what
 * each step's drain took, at the drain's own boundary (review thread 2), so a step that drains a posted batch counts
 * it; the figures are equal over two runs of the same lock-step; and the low-level figures are equal between a
 * recording and its replay, because the replay's feeder posts exactly the batches the recording's drains took. The
 * high-level figures (the routing inbox, and so `oldestAgeMax`, which includes it) depend on wall-clock thread timing
 * in a free run and a replay has no routing thread, so they are not compared across a replay.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class RoutedQueueDepthReproducibilityTest : DispatcherKoinTestBase() {
	private val runs = RoutedReplayRuns()

	private fun recordWithGauge(): Pair<DispatcherQueueGauge, CommandStreamRecording> {
		val gauge = DispatcherQueueGauge()
		return gauge to runs.record(RoutedLockStep(), queueGauge = gauge)
	}

	@Test
	fun `a lock-stepped run counts the batches its drains take and repeats its figures`() {
		val (first, _) = recordWithGauge()
		val (second, _) = recordWithGauge()

		val figures = first.figures()
		val low = checkNotNull(figures.lowDistribution) { "low-level depths of a routed run" }
		assertThat(low.keys.any { it != "0" }, name = "a step's drain took a posted batch").isTrue()
		assertThat(figures.highDistribution, name = "high-level depths").isNotNull()
		assertThat(second.figures(), name = "the second run's figures").isEqualTo(figures)
	}

	@Test
	fun `a replay has the low-level figures of its recording`() {
		val (recorded, recording) = recordWithGauge()
		val replayed = DispatcherQueueGauge()

		val verdict = runs.replay(recording, queueGauge = replayed)

		assertThat(verdict).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat(replayed.figures().lowDistribution, name = "low-level depths")
			.isEqualTo(recorded.figures().lowDistribution)
		assertThat(replayed.figures().lowOldestAgeMax, name = "largest low-level oldest age")
			.isEqualTo(recorded.figures().lowOldestAgeMax)
	}
}
