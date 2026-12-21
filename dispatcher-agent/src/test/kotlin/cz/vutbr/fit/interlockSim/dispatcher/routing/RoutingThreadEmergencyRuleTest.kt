/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1735): the routing thread never carries an emergency command.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The rule of Issue #1735 (traffic-simulation-expert ruling, command-model ADR part 1, emergency path): an emergency
 * command reaches the emergency queue directly from the dispatcher's tool and is never part of a routing batch, so a
 * high-level emergency `cancel_route` that reaches the routing thread is refused `DROPPED_INVALID` at translation, with
 * a text that says so. The text no longer claims the channel is "not wired yet".
 */
class RoutingThreadEmergencyRuleTest {
	private val published =
		DispatchLoopSnapshot.EMPTY.let {
			it.copy(
				tick = 3L,
				snapshot = it.snapshot.copy(routes = listOf(RouteReading("R1", "T1", "S1", "S3", listOf("y1"), entered = false)))
			)
		}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `an emergency cancel_route that reaches the routing thread is refused as never routed`() {
		val pipeline = RoutedPipeline(snapshotSource = { published }, routeTable = RouteTable.EMPTY)
		try {
			pipeline.start()
			pipeline.handOff.handOverCycle(
				observedTick = 3L,
				decisions = listOf(HighLevelCommand.CancelRoute("R1", emergency = true)),
				author = ActionAuthor.LLM,
				reason = ""
			)

			val refusal = awaitRefusal(pipeline)

			assertThat(refusal, name = "the refusal at translation").isNotNull()
			assertThat(refusal!!.denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
			assertThat(refusal.denial.detail).contains("emergency queue")
			assertThat(refusal.denial.detail).doesNotContain("not wired")
		} finally {
			pipeline.close()
		}
	}

	private fun awaitRefusal(pipeline: RoutedPipeline): RoutedRefusal? {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
		while (System.nanoTime() < deadline) {
			val refusal = pipeline.ledger.drainRefusals().firstOrNull()
			if (refusal != null) return refusal
			Thread.sleep(10)
		}
		return null
	}
}
