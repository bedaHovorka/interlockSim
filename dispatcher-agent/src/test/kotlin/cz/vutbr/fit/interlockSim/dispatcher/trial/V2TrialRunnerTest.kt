/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** What the V2 trial runner records of a trial and its replay (Issue #1630 review). */
@DisplayName("The V2 trial runner attributes results, emergencies and failures per call (Issue #1630)")
class V2TrialRunnerTest : DispatcherKoinTestBase() {
	private val corpus = V2TrialCorpus.load()
	private val runner = V2TrialRunner(track = { it.tracked() })

	/** Answers the target cycle's first turn with [calls] in one reply, then ends the cycle. */
	private class OneReply(
		private val calls: List<String>
	) : ModelBackend {
		override fun chat(turn: ChatTurn): String =
			if (turn.turnInCycle == 0) CorpusScript.toolCallsReply(calls, 1) else CorpusScript.DONE_REPLY
	}

	@Test
	fun `each call of one reply gets its own tool result`() {
		val entry = corpus.first { it.targetTool == "set_route" }
		val reply =
			OneReply(
				listOf(
					CorpusScript.call("set_route", "train" to "Train #999999", "target" to "nowhere"),
					CorpusScript.call("no_op", "reason" to "wait")
				)
			)

		val record = runner.trial(entry, reply)

		assertThat(record.calls.map { it.tool }).containsExactly("set_route", "no_op")
		val (refused, noOp) = record.calls
		assertThat(refused.result, name = "set_route result").isNotNull().contains("REFUSED (UNKNOWN_TRAIN")
		assertThat(noOp.result.orEmpty(), name = "no_op result").contains("Tool no_op returned")
		assertThat(noOp.result.orEmpty(), name = "no_op result").doesNotContain("REFUSED")
	}
}
