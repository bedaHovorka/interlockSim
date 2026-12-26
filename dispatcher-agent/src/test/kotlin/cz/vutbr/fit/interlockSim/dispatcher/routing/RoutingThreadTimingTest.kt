/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): the routing thread is never waited for; a late command commits at the next drain or is stale.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch

/**
 * ADR part 1 §1-§2 (R8 as amended): the output of the routing thread is committed at the first control-step
 * drain D after it arrives, and the simulation never waits for it. The tests hold the routing thread on a
 * latch the test opens after a number of drains, never on a sleep.
 */
class RoutingThreadTimingTest {
	@Test
	fun `a late batch commits at the next drain and the clock advances while it is held`() {
		val release = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforeTranslate(batch: HighLevelCycleBatch) {
					check(RoutingHarness.await(release)) { "the test never released the routing thread" }
				}
			}
		RoutingHarness(hooks).use { harness ->
			harness.step()
			harness.handOver("T1")
			val heldDrains = (1..HELD_DRAINS).map { harness.step() }

			assertThat(heldDrains, name = "drain ticks while the routing thread is held")
				.isEqualTo((2L..(HELD_DRAINS + 1L)).toList())
			assertThat(harness.admitted, name = "admitted while held").isEmpty()
			assertThat(harness.pipeline.stamps.stamps(), name = "stamps while held").isEmpty()

			release.countDown()
			assertThat(harness.awaitPosted(), name = "routing thread posted").isTrue()
			val d = harness.step()

			assertThat(harness.admitted).containsExactly("T1")
			val stamp =
				harness.pipeline.stamps
					.stamps()
					.single()
			assertThat(stamp.observedTick, name = "O").isEqualTo(1L)
			assertThat(stamp.snapshotTick, name = "N").isEqualTo(HELD_DRAINS + 1L)
			assertThat(stamp.drainTick, name = "D").isEqualTo(d)
			assertThat(stamp.result).isEqualTo(CommitResult.Admitted)
		}
	}

	@Test
	fun `a batch older than K at its drain is refused with STALE_SNAPSHOT and reaches the next observation`() {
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
			harness.handOver("T1", "T2")
			assertThat(RoutingHarness.await(translated), name = "translated").isTrue()
			repeat(LowLevelDrain.STALENESS_BOUND_STEPS + 1) { harness.step() }

			release.countDown()
			assertThat(harness.awaitPosted(), name = "routing thread posted").isTrue()
			harness.step()

			assertThat(harness.admitted, name = "admitted").isEmpty()
			val stamps = harness.pipeline.stamps.stamps()
			assertThat(stamps).hasSize(2)
			stamps.forEach { stamp ->
				assertThat(stamp.drainTick - stamp.snapshotTick, name = "D - N")
					.isEqualTo(LowLevelDrain.STALENESS_BOUND_STEPS + 2L)
				val refused = stamp.result as CommitResult.Refused
				assertThat(refused.denial.code).isEqualTo(DenialCode.STALE_SNAPSHOT)
			}
			val stale = harness.actionOutcomes.map { it.denial }
			assertThat(stale).hasSize(2)
			stale.forEach { assertThat(it).isNotNull().isInstanceOf(Denial.Stale::class) }
			assertThat(harness.actionOutcomes.map { it.authored.author })
				.containsExactly(ActionAuthor.LLM, ActionAuthor.LLM)
			val seen = harness.outcomes.drainSince(0L)
			assertThat(seen).hasSize(2)
			seen.forEach { assertThat(it).isInstanceOf(AppliedOutcome.Stale::class) }
		}
	}

	@Test
	fun `a batch at exactly K commits`() {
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
			repeat(LowLevelDrain.STALENESS_BOUND_STEPS - 1) { harness.step() }

			release.countDown()
			assertThat(harness.awaitPosted(), name = "routing thread posted").isTrue()
			harness.step()

			val stamp =
				harness.pipeline.stamps
					.stamps()
					.single()
			assertThat(stamp.drainTick - stamp.snapshotTick, name = "D - N")
				.isEqualTo(LowLevelDrain.STALENESS_BOUND_STEPS.toLong())
			assertThat(harness.admitted).containsExactly("T1")
		}
	}

	@Test
	fun `every recorded command has O at most N at most D and run-wide seq in drain order`() {
		RoutingHarness().use { harness ->
			harness.step()
			harness.handOver("T1", "T2")
			assertThat(harness.awaitPosted(), name = "first batch posted").isTrue()
			harness.step()
			harness.step()
			harness.handOver("T3")
			assertThat(harness.awaitPosted(), name = "second batch posted").isTrue()
			harness.step()

			val stamps = harness.pipeline.stamps.stamps()
			assertThat(stamps.map { it.seq }).containsExactly(0L, 1L, 2L)
			assertThat(stamps.map { it.cycleId }).containsExactly(1L, 1L, 2L)
			stamps.forEach { stamp ->
				assertThat(stamp.observedTick <= stamp.snapshotTick, name = "O <= N of $stamp").isTrue()
				assertThat(stamp.snapshotTick <= stamp.drainTick, name = "N <= D of $stamp").isTrue()
			}
			assertThat(harness.admitted).containsExactly("T1", "T2", "T3")
		}
	}

	private companion object {
		const val HELD_DRAINS = 4
	}
}
