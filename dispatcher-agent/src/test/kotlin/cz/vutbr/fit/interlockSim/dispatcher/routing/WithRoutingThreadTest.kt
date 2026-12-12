/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): the run bracket of the routing thread gives every run fresh routing state.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * [withRoutingThread], the production bracket of the driver loop (Issue #1481, fix round 1): the routing thread
 * starts before the run's first cycle and stops after its last, once per run, and the wrapped action can run
 * again on the same pipeline (a GUI Stop and Start of an LLM example on the same context) with a working routing
 * thread and nothing of the run before.
 */
class WithRoutingThreadTest {
	@Test
	fun `the same wrapped action runs twice on one pipeline and the second run carries nothing of the first`() {
		RoutingHarness().use { harness ->
			val pipeline = harness.pipeline
			var run = 0
			val action =
				withRoutingThread(pipeline) {
					run++
					assertThat(pipeline.routingThread.isAlive, name = "routing thread alive in run $run").isTrue()
					harness.handOver("T$run")
					check(harness.awaitPosted()) { "run $run: nothing posted" }
					harness.step()
					// A batch routed after the run's last drain: it must never commit in the next run.
					harness.handOver("LEFTOVER$run")
					check(harness.awaitPosted()) { "run $run: leftover not posted" }
				}

			runBlocking { action() }
			assertThat(pipeline.routingThread.isAlive, name = "routing thread after run 1").isFalse()
			val firstRun = pipeline.current
			val firstRunStamps = pipeline.stamps.stamps()
			runBlocking { action() }

			assertThat(harness.admitted, name = "admitted over both runs").containsExactly("T1", "T2")
			assertThat(pipeline.current, name = "second run's state").isNotSameInstanceAs(firstRun)
			assertThat(firstRunStamps.map { it.cycleId }, name = "run 1 cycle ids").containsExactly(1L)
			val secondRunStamps = pipeline.stamps.stamps()
			assertThat(secondRunStamps.map { it.cycleId }, name = "run 2 cycle ids, counted afresh").containsExactly(1L)
			assertThat(secondRunStamps.map { it.seq }, name = "run 2 seq, counted afresh").containsExactly(0L)
			assertThat(pipeline.routingThread.isAlive, name = "routing thread after run 2").isFalse()
		}
	}

	@Test
	fun `a control step between the end of a run and the next start drains reports and stamps nothing`() {
		RoutingHarness().use { harness ->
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
					DispatchDecision.ApproveTrain("REFUSED"),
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
		RoutingHarness().use { harness ->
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
	fun `a new run starts with an empty hand-off`() {
		val handOff = RoutingHandOff()
		handOff.postAll(listOf(DispatchDecision.ApproveTrain("T1")), ActionAuthor.LLM, "")
		handOff.openRun()

		val batch = handOff.handOverCycle(0L, emptyList(), ActionAuthor.LLM, "")

		assertThat(batch, name = "an earlier run's collected emission is not handed over").isNull()
		assertThat(handOff.pendingBatches()).isEqualTo(0)
	}
}
