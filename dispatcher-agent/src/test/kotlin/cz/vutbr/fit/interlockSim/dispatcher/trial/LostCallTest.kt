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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** A call Koog drops because text stands beside it in a reply to a tool result is lost and not legal (Issue #1828). */
@DisplayName("#1828 — a tool call Koog never ran is lost, not legal")
class LostCallTest : DispatcherKoinTestBase() {
	/** Answers the judged cycle's turns with [replies], then with a text end. */
	private class Scripted(
		private val replies: List<(ChatTurn) -> String>
	) : ModelBackend {
		override fun chat(turn: ChatTurn): String =
			replies.getOrNull(turn.turnInCycle)?.invoke(turn) ?: CorpusScript.DONE_REPLY
	}

	private fun callReply(
		call: String,
		content: String
	): String {
		val reply = CorpusScript.toolCallReply(call, 1)
		assertThat(reply).contains(EMPTY_CONTENT)
		return reply.replace(EMPTY_CONTENT, """"content":"$content"""")
	}

	private fun noOp(content: String = ""): String = callReply(CorpusScript.call("no_op"), content)

	/** An approval of the train the cycle message asks to approve, with [content] beside the call. */
	private fun approval(content: String): (ChatTurn) -> String =
		{ turn ->
			val train = TrialJudge.approvableIn(turn.cycleMessage).first()
			callReply(CorpusScript.call("approve_train", "trainId" to train), content)
		}

	private fun trial(
		mode: ToolMode,
		replies: List<(ChatTurn) -> String>,
		injectDenial: Boolean = false
	): TrialRecord {
		val entry = V2TrialCorpus.load().filter { it.targetTool == "approve_train" }.minBy { it.step }
		return V2TrialRunner(toolMode = mode, track = { it.tracked() })
			.trial(entry, Scripted(replies), injectDenial = injectDenial)
	}

	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `a call beside text in the second reply is lost and not legal, a no_op too`(mode: ToolMode) {
		listOf({ _: ChatTurn -> noOp("Nothing else.") }, approval("I approve it.")).forEach { second ->
			val calls = trial(mode, listOf({ noOp() }, second)).calls

			assertThat(calls.map { it.lost }, name = "lost").isEqualTo(listOf(false, true))
			assertThat(calls.map { it.legal }, name = "legal").isEqualTo(listOf(true, false))
			assertThat(calls.last().result, name = "the lost call's result").isNull()
		}
	}

	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `the same calls with a result stay legal, beside text in the first reply too`(mode: ToolMode) {
		val calls = trial(mode, listOf({ noOp("I look at the trains.") }, approval(""))).calls

		assertThat(calls.map { it.result != null }, name = "have a result").isEqualTo(listOf(true, true))
		assertThat(calls.map { it.lost }, name = "lost").isEqualTo(listOf(false, false))
		assertThat(calls.map { it.legal }, name = "legal").isEqualTo(listOf(true, true))
	}

	@Test
	fun `a lost correction does not correct the injected denial`() {
		val corrected = { content: String ->
			trial(ToolMode.INLINED_TOOL_CALLS, listOf({ noOp() }, approval(content)), injectDenial = true)
				.correctedAfterDenial
		}

		assertThat(corrected(""), name = "the call ran").isEqualTo(true)
		assertThat(corrected("I approve it instead."), name = "the call is lost").isEqualTo(false)
	}

	@Test
	fun `only a last reply to a tool result with text and calls inside the deadline drops its calls`() {
		val drops = { replies: List<String>, wallNanos: Long ->
			val cycle = replies.mapIndexed { i, r -> ChatExchange(ChatTurn(1L, "", i, "{}", ""), r, wallNanos) }
			V2TrialRunner.dropsCalls(cycle, DEADLINE_NANOS)
		}

		assertThat(drops(listOf(noOp(), noOp("Done.")), 0L), name = "text and a call").isTrue()
		assertThat(drops(listOf(noOp(), noOp(" ")), 0L), name = "blank text and a call").isTrue()
		assertThat(drops(listOf(noOp(), noOp()), 0L), name = "a call only: the iteration cap").isFalse()
		assertThat(drops(listOf(noOp(), CorpusScript.DONE_REPLY), 0L), name = "text only").isFalse()
		assertThat(drops(listOf(noOp("Done.")), 0L), name = "the first reply of a cycle").isFalse()
		assertThat(
			drops(listOf(noOp(), noOp("Done."), CorpusScript.DONE_REPLY), 0L),
			name = "a reply that another request follows"
		).isFalse()
		assertThat(drops(listOf(noOp(), noOp("Done.")), DEADLINE_NANOS / 2), name = "at the deadline").isFalse()
		assertThat(drops(emptyList(), 0L), name = "no reply").isFalse()
	}

	private companion object {
		const val EMPTY_CONTENT = """"content":"""""
		const val DEADLINE_NANOS = 1_000L
	}
}
