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
 * The queue figures of a lock-stepped routed run (Issue #1624, ruling tests 5 and 6): sampled before the drain, so a
 * step that drains a posted batch sees it waiting; equal over two runs of the same lock-step; and equal between a
 * recording and its replay, whose feeder posts before the sample as the routing thread did.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class RoutedQueueDepthReproducibilityTest : DispatcherKoinTestBase() {
	private val runs = RoutedReplayRuns()

	private fun recordWithGauge(): Pair<DispatcherQueueGauge, CommandStreamRecording> {
		val gauge = DispatcherQueueGauge()
		return gauge to runs.record(RoutedLockStep(), queueGauge = gauge)
	}

	@Test
	fun `a lock-stepped run samples posted batches before their drain and repeats its figures`() {
		val (first, _) = recordWithGauge()
		val (second, _) = recordWithGauge()

		val figures = first.figures()
		val low = checkNotNull(figures.lowDistribution) { "low-level depths of a routed run" }
		assertThat(low.keys.any { it != "0" }, name = "a step saw a posted batch waiting at its drain").isTrue()
		assertThat(figures.highDistribution, name = "high-level depths").isNotNull()
		assertThat(second.figures(), name = "the second run's figures").isEqualTo(figures)
	}

	@Test
	fun `a replay samples the figures its recording sampled`() {
		val (recorded, recording) = recordWithGauge()
		val replayed = DispatcherQueueGauge()

		val verdict = runs.replay(recording, queueGauge = replayed)

		assertThat(verdict).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat(replayed.figures().lowDistribution, name = "low-level depths")
			.isEqualTo(recorded.figures().lowDistribution)
		assertThat(replayed.figures().oldestAgeMax, name = "largest oldest age")
			.isEqualTo(recorded.figures().oldestAgeMax)
	}
}
