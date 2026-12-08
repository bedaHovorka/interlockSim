/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): a failing batch never kills the routing thread silently.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The routing thread is supervised as `AgentDriverLoop` is (Issue #847 R4-2; Issue #1481 fix round 1): a batch
 * whose routing throws is refused, reported and counted, and the thread goes on with the next batch.
 */
class RoutingThreadSupervisionTest {
	@Test
	fun `a batch whose routing throws is refused DROPPED_INVALID and the next batch still commits`() {
		val thrown = AtomicBoolean(false)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforePost(batch: LowLevelBatch) {
					if (thrown.compareAndSet(false, true)) throw IllegalStateException("translator failure")
				}
			}
		RoutingHarness(hooks).use { harness ->
			harness.step()
			harness.handOver("T1")
			harness.handOver("T2")
			assertThat(harness.awaitPosted(), name = "second batch posted").isTrue()

			harness.step()

			assertThat(harness.admitted, name = "admitted").containsExactly("T2")
			val refused = harness.actionOutcomes.single { it.denial != null }
			assertThat(refused.denial?.code, name = "refusal code").isEqualTo(DenialCode.DROPPED_INVALID)
			assertThat(refused.denial?.detail.orEmpty(), name = "refusal detail").startsWith("Routing failed")
			assertThat(refused.subject?.trainId, name = "refused train").isEqualTo("T1")
			assertThat(harness.pipeline.ledger.pendingCommands(), name = "commands left registered").isEqualTo(0)
			val thread = harness.pipeline.routingThread
			assertThat(thread.failureCount, name = "failed batches").isEqualTo(1L)
			assertThat(thread.lastFailure).isNotNull().messageContains("translator failure")
			assertThat(thread.isAlive, name = "routing thread alive").isTrue()
		}
	}

	@Test
	fun `an Error thrown while routing a batch is refused and logged and the thread goes on`() {
		val thrown = AtomicBoolean(false)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforePost(batch: LowLevelBatch) {
					if (thrown.compareAndSet(false, true)) throw AssertionError("broken invariant")
				}
			}
		RoutingHarness(hooks).use { harness ->
			harness.step()
			harness.handOver("T1")
			harness.handOver("T2")
			assertThat(harness.awaitPosted(), name = "second batch posted").isTrue()

			harness.step()

			assertThat(harness.admitted, name = "admitted").containsExactly("T2")
			val refused = harness.actionOutcomes.single { it.denial != null }
			assertThat(refused.denial?.detail.orEmpty(), name = "refusal detail").startsWith("Routing failed")
			val thread = harness.pipeline.routingThread
			assertThat(thread.lastFailure).isNotNull().isInstanceOf(AssertionError::class)
			assertThat(thread.isAlive, name = "routing thread alive").isTrue()
		}
	}

	@Test
	fun `a routing thread starts once`() {
		val thread =
			RoutingThread(
				RoutingHandOff(),
				{ error("never read") },
				RouteTable.EMPTY,
				LowLevelCommandQueue(),
				RoutedCommandLedger()
			)
		thread.start()
		try {
			assertFailure { thread.start() }.isInstanceOf(IllegalStateException::class)
		} finally {
			thread.close()
		}
	}
}
