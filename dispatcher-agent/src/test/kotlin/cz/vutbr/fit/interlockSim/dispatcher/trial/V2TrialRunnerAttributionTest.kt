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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * The trial judge charges each call with its own tool result line, never with the block of its reply (Issue #1722):
 * a refused `set_route` next to a `no_op` must not make the `no_op` carry the refusal, nor the refusal's size cap
 * the whole block.
 */
@DisplayName("The V2 trial judge attributes one result line to each call of a reply (Issue #1722)")
class V2TrialRunnerAttributionTest : DispatcherKoinTestBase() {
	private val entry = V2TrialCorpus.load().first { it.targetTool == "set_route" }

	/** Answers the target cycle's first turn with [calls] in one reply, then ends the cycle. */
	private class OneReply(
		private val calls: (ChatTurn) -> List<String>
	) : ModelBackend {
		override fun chat(turn: ChatTurn): String =
			if (turn.turnInCycle == 0) CorpusScript.toolCallsReply(calls(turn), 1) else CorpusScript.DONE_REPLY
	}

	private fun runnerOf(mode: ToolMode) = V2TrialRunner(toolMode = mode, track = { it.tracked() })

	@ParameterizedTest
	@EnumSource(value = ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `a refused set_route and a no_op give one result line each and no defect`(mode: ToolMode) {
		val reply =
			OneReply {
				listOf(
					CorpusScript.call("set_route", "train" to "Train #999999", "target" to "nowhere"),
					CorpusScript.call("no_op", "reason" to "wait")
				)
			}

		val record = runnerOf(mode).trial(entry, reply)

		assertThat(record.runFailure, name = "run failure").isNull()
		assertThat(record.calls.map { it.tool }).containsExactly("set_route", "no_op")
		val (refused, noOp) = record.calls
		assertThat(refused.result, name = "set_route result").isNotNull().startsWith("Tool set_route returned")
		assertThat(noOp.result, name = "no_op result").isNotNull().startsWith("Tool no_op returned")
		record.calls.forEach {
			assertThat(RESULT_LINE.findAll(it.result.orEmpty()).count(), name = "${it.tool} result lines").isEqualTo(1)
		}
		assertThat(record.defects(), name = "defects").isEmpty()
	}

	@ParameterizedTest
	@EnumSource(value = ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `the k-th call of one tool gets the k-th result line`(mode: ToolMode) {
		val reply =
			OneReply { turn ->
				val next = checkNotNull(NEXT_STEP.find(turn.cycleMessage)) { "no active train with a next section" }
				listOf(
					CorpusScript.call("set_route", "train" to next.groupValues[1], "target" to next.groupValues[2]),
					CorpusScript.call("no_op", "reason" to "wait"),
					CorpusScript.call("set_route", "train" to "Train #999998", "target" to "elsewhere")
				)
			}

		val record = runnerOf(mode).trial(entry, reply)

		assertThat(record.calls.map { it.tool }).containsExactly("set_route", "no_op", "set_route")
		val (first, noOp, second) = record.calls
		assertThat(first.result.orEmpty(), name = "first set_route").startsWith("Tool set_route returned: accepted")
		assertThat(noOp.result.orEmpty(), name = "no_op").startsWith("Tool no_op returned")
		assertThat(second.result.orEmpty(), name = "second set_route").contains("REFUSED (UNKNOWN_TRAIN")
		record.calls.forEach {
			assertThat(RESULT_LINE.findAll(it.result.orEmpty()).count(), name = "${it.tool} result lines").isEqualTo(1)
		}
		assertThat(record.defects(), name = "defects").isEmpty()
	}

	private companion object {
		val RESULT_LINE = Regex("""Tool \w+ returned""")
		val NEXT_STEP = Regex("""- (Train #\d+) \(active\).*NEXT SECTION: set_route target "(\w+)"""")
	}
}
