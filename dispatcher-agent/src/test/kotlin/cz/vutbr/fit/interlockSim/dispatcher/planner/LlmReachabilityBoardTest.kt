/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** The "LLM unreachable since T" rule of the agent-architect ruling of 2026-12-12 (Issue #1626). */
@DisplayName("LlmReachabilityBoard: the unreachable signal (Issue #1626)")
class LlmReachabilityBoardTest {
	private val board = LlmReachabilityBoard()

	@Test
	fun `a run starts reachable`() {
		assertThat(board.latest).isEqualTo(LlmReachability.REACHABLE)
	}

	@Test
	fun `the first TRANSPORT cycle turns the line on with that cycle's simulated time`() {
		board.onCycle(null, 10.0, gotReply = true)
		board.onCycle(SilentCycleCause.TRANSPORT, 20.0, gotReply = false)
		board.onCycle(SilentCycleCause.TRANSPORT, 30.0, gotReply = false)

		assertThat(board.latest.unreachableSince).isEqualTo(20.0)
		assertThat(board.latest.outages).isEqualTo(1)
	}

	@Test
	fun `a BREAKER_OPEN cycle keeps the current state either way`() {
		board.onCycle(SilentCycleCause.BREAKER_OPEN, 5.0, gotReply = false)
		assertThat(board.latest.unreachableSince, name = "before an outage").isNull()

		board.onCycle(SilentCycleCause.TRANSPORT, 20.0, gotReply = false)
		board.onCycle(SilentCycleCause.BREAKER_OPEN, 25.0, gotReply = false)
		assertThat(board.latest.unreachableSince, name = "during an outage").isEqualTo(20.0)
	}

	@Test
	fun `deadline misses never turn the line on`() {
		repeat(5) { board.onCycle(SilentCycleCause.TIMEOUT, it.toDouble(), gotReply = false) }
		board.onCycle(SilentCycleCause.BREAKER_OPEN, 6.0, gotReply = false)

		assertThat(board.latest).isEqualTo(LlmReachability.REACHABLE)
	}

	@Test
	fun `the first cycle with an HTTP reply turns the line off, whatever its outcome`() {
		board.onCycle(SilentCycleCause.TRANSPORT, 20.0, gotReply = false)
		board.onCycle(SilentCycleCause.TIMEOUT, 25.0, gotReply = false)
		assertThat(board.latest.unreachableSince, name = "a miss without a reply").isEqualTo(20.0)

		board.onCycle(SilentCycleCause.NO_TOOL_CALL, 30.0, gotReply = true)
		assertThat(board.latest.unreachableSince, name = "after a reply").isNull()
		assertThat(board.latest.lastOutageSince, name = "the outage's T is kept").isEqualTo(20.0)
	}

	@Test
	fun `each outage from on to off counts once`() {
		board.onCycle(SilentCycleCause.TRANSPORT, 20.0, gotReply = false)
		board.onCycle(null, 30.0, gotReply = true)
		board.onCycle(SilentCycleCause.TRANSPORT, 40.0, gotReply = false)
		board.onCycle(SilentCycleCause.TRANSPORT, 50.0, gotReply = false)

		assertThat(board.latest.outages).isEqualTo(2)
		assertThat(board.latest.unreachableSince).isEqualTo(40.0)
	}

	@Test
	fun `each outage keeps its own start time, in order`() {
		board.onCycle(SilentCycleCause.TRANSPORT, 20.0, gotReply = false)
		board.onCycle(null, 30.0, gotReply = true)
		board.onCycle(SilentCycleCause.TRANSPORT, 40.0, gotReply = false)

		assertThat(board.latest.outageStarts).containsExactly(20.0, 40.0)
		assertThat(board.latest.lastOutageSince).isEqualTo(40.0)
	}

	@Test
	fun `the kept start times are bounded to the latest ones while the count goes on`() {
		val total = LlmReachability.MAX_KEPT_OUTAGE_STARTS + 3
		repeat(total) { index ->
			board.onCycle(SilentCycleCause.TRANSPORT, index * 10.0, gotReply = false)
			board.onCycle(null, index * 10.0 + 5.0, gotReply = true)
		}

		assertThat(board.latest.outages).isEqualTo(total)
		assertThat(board.latest.outageStarts.size).isEqualTo(LlmReachability.MAX_KEPT_OUTAGE_STARTS)
		assertThat(board.latest.outageStarts.first()).isEqualTo(30.0)
		assertThat(board.latest.lastOutageSince).isEqualTo((total - 1) * 10.0)
	}
}
