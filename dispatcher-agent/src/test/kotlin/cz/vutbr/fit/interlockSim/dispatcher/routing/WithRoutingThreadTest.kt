/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481, #1585): the run bracket of the routing thread; a pipeline runs once.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * [withRoutingThread], the production bracket of the driver loop (Issue #1481, fix round 1): the routing thread
 * starts before the run's first cycle and stops after its last. Since Issue #1585 (owner ruling R43) a pipeline runs
 * once, as its context does: a second run of the same pipeline throws, and a Start after Stop gets a fresh context
 * with a fresh pipeline. The multi-run cases of #1481 are converted to that rule, not deleted.
 */
class WithRoutingThreadTest {
	@Test
	fun `the wrapped action runs once per pipeline and a second run of the same pipeline throws`() {
		RoutingHarness(startPipeline = false).use { harness ->
			val pipeline = harness.pipeline
			val action =
				withRoutingThread(pipeline) {
					assertThat(pipeline.routingThread.isAlive, name = "routing thread alive in the run").isTrue()
					harness.handOver("T1")
					check(harness.awaitPosted()) { "nothing posted" }
					harness.step()
					// A batch routed after the run's last drain: it must never commit.
					harness.handOver("LEFTOVER")
					check(harness.awaitPosted()) { "leftover not posted" }
				}

			runBlocking { action() }
			val firstRun = pipeline.current
			val stamps = pipeline.stamps.stamps()

			assertFailure { runBlocking { action() } }.isInstanceOf(IllegalStateException::class)
			harness.step()
			assertThat(harness.admitted, name = "admitted").containsExactly("T1")
			assertThat(pipeline.current, name = "the pipeline's one run").isSameInstanceAs(firstRun)
			assertThat(stamps.map { it.cycleId }, name = "cycle ids").containsExactly(1L)
			assertThat(pipeline.stamps.stamps(), name = "stamps after the refused second run").isEqualTo(stamps)
			assertThat(pipeline.routingThread.isAlive, name = "routing thread after the run").isFalse()
		}
	}

	@Test
	fun `a control step after the end of the run drains reports and stamps nothing`() {
		RoutingHarness(startPipeline = false).use { harness ->
			val pipeline = harness.pipeline
			val action =
				withRoutingThread(pipeline) {
					harness.handOver("T1")
					check(harness.awaitPosted()) { "nothing posted" }
					harness.step()
					harness.handOver("LEFTOVER")
					check(harness.awaitPosted()) { "leftover not posted" }
				}
			runBlocking { action() }
			val ended = pipeline.current
			val refused =
				RoutedDecision(
					HighLevelCommand.ApproveTrain("REFUSED"),
					CommandCorrelationMap.CommandAndTick(CommandId(Long.MAX_VALUE), 0L, ActionAuthor.LLM, "")
				)
			ended.ledger.refuse(refused, Denial.Plain(DenialCode.DROPPED_INVALID, "pending refusal of the ended run"), 1L)
			val stampsAtEnd = ended.stamps.stamps()
			val outcomesAtEnd = harness.actionOutcomes.toList()

			harness.step()

			assertThat(ended.closed, name = "ended run closed").isTrue()
			assertThat(harness.admitted, name = "admitted").containsExactly("T1")
			assertThat(ended.stamps.stamps(), name = "ended run's stamps").isEqualTo(stampsAtEnd)
			assertThat(harness.actionOutcomes.toList(), name = "outcomes reported").isEqualTo(outcomesAtEnd)
		}
	}

	@Test
	fun `a run whose action throws still stops its routing thread`() {
		RoutingHarness(startPipeline = false).use { harness ->
			val pipeline = harness.pipeline
			val action = withRoutingThread(pipeline) { error("driver failure") }

			assertFailure { runBlocking { action() } }.hasMessage("driver failure")

			assertThat(pipeline.routingThread.isAlive, name = "routing thread after the failed run").isFalse()
		}
	}

	@Test
	fun `without a routed pipeline the action is returned unchanged`() {
		val action: suspend () -> Unit = {}

		assertThat(withRoutingThread(null, action)).isSameInstanceAs(action)
	}

	@Test
	fun `a hand-off whose run ended hands nothing over and opens no second run`() {
		val handOff = RoutingHandOff()
		handOff.openRun()
		handOff.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM, "")
		handOff.endRun()

		val batch = handOff.handOverCycle(0L, emptyList(), ActionAuthor.LLM, "")

		assertThat(batch, name = "the ended run's collected emission is not handed over").isNull()
		assertThat(handOff.pendingBatches()).isEqualTo(0)
		assertFailure { handOff.openRun() }.isInstanceOf(IllegalStateException::class)
	}
}
