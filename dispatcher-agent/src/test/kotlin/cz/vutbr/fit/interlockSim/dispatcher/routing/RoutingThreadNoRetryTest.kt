/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): ADR part 1 §3.3, the routing thread has no retry loop.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch

/**
 * `RoutingThreadNoRetryTest` of ADR part 1 ("Named tests", §3.3): a command refused at commit is translated
 * exactly once, and nothing is re-posted until the next LLM cycle hands a new batch over. The control tick
 * stays the retry clock; the LLM sees the refusal in its next observation.
 */
class RoutingThreadNoRetryTest {
	@Test
	fun `a command refused at commit is translated once and never re-posted`() {
		val translated = CountDownLatch(1)
		val release = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforePost(batch: LowLevelBatch) {
					translated.countDown()
					check(RoutingHarness.await(release)) { "the test never released the routing thread" }
				}
			}
		RoutingHarness(hooks).use { harness ->
			harness.step()
			harness.handOver("T1")
			assertThat(RoutingHarness.await(translated), name = "translated").isTrue()
			repeat(LowLevelDrain.STALENESS_BOUND_STEPS + 1) { harness.step() }
			release.countDown()
			assertThat(harness.awaitPosted(), name = "posted").isTrue()
			harness.step()
			assertThat(harness.pipeline.stamps.stamps(), name = "the refused command").hasSize(1)

			repeat(LATER_DRAINS) { harness.step() }

			assertThat(harness.pipeline.routingThread.translatedBatches, name = "batches translated").isEqualTo(1L)
			assertThat(harness.pipeline.stamps.stamps(), name = "commands drained").hasSize(1)
			assertThat(harness.admitted, name = "admitted").isEmpty()
			assertThat(harness.pipeline.queue.approximateSize(), name = "queued commands").isEqualTo(0)
		}
	}

	private companion object {
		const val LATER_DRAINS = 5
	}
}
