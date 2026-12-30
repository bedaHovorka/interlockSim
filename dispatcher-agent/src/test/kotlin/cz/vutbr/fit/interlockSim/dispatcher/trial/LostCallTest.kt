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
import assertk.assertions.isBetween
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.TimeoutNoOpCause
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * A call Koog drops because text stands beside it in a reply to a tool result is lost and not legal (Issue #1828). The
 * production agent on V2 no longer drops it (Issue #1830); the detector stays, and is tested on exchanges of its own.
 */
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
	fun `a call beside text in the second reply runs, is not lost and is legal, a no_op too`(mode: ToolMode) {
		listOf({ _: ChatTurn -> noOp("Nothing else.") }, approval("I approve it.")).forEach { second ->
			val calls = trial(mode, listOf({ noOp() }, second)).calls

			assertThat(calls.map { it.lost }, name = "lost").isEqualTo(listOf(false, false))
			assertThat(calls.map { it.legal }, name = "legal").isEqualTo(listOf(true, true))
			assertThat(calls.last().result, name = "the second call's result").isNotNull()
		}
	}

	/** At the iteration cap the last reply's calls get no result either, but the cycle fails: nothing was dropped. */
	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `calls beside text up to the iteration cap are not lost`(mode: ToolMode) {
		val record = trial(mode, List(MORE_THAN_THE_CAP) { noOpTurn("Once more.") })

		val calls = record.calls
		assertThat(calls.size, name = "calls").isBetween(2, MORE_THAN_THE_CAP - 1)
		assertThat(calls.last().result, name = "the cycle ended at a call").isNull()
		assertThat(calls.filter { it.lost }, name = "lost").isEmpty()
	}

	private fun noOpTurn(content: String): (ChatTurn) -> String = { noOp(content) }

	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `the same calls with a result stay legal, beside text in the first reply too`(mode: ToolMode) {
		val calls = trial(mode, listOf({ noOp("I look at the trains.") }, approval(""))).calls

		assertThat(calls.map { it.result != null }, name = "have a result").isEqualTo(listOf(true, true))
		assertThat(calls.map { it.lost }, name = "lost").isEqualTo(listOf(false, false))
		assertThat(calls.map { it.legal }, name = "legal").isEqualTo(listOf(true, true))
	}

	@Test
	fun `a correction beside text corrects the injected denial`() {
		val corrected = { content: String ->
			trial(ToolMode.INLINED_TOOL_CALLS, listOf({ noOp() }, approval(content)), injectDenial = true)
				.correctedAfterDenial
		}

		assertThat(corrected(""), name = "the call ran").isEqualTo(true)
		assertThat(corrected("I approve it instead."), name = "the call beside text ran").isEqualTo(true)
	}

	private fun drops(
		replies: List<String>,
		wallNanos: Long,
		cycleFailed: Boolean = false
	): Boolean = V2TrialRunner.dropsCalls(exchanges(replies, wallNanos), DEADLINE_NANOS, cycleFailed)

	private fun exchanges(
		replies: List<String>,
		wallNanos: Long = 0L
	): List<ChatExchange> = replies.mapIndexed { i, r -> ChatExchange(ChatTurn(1L, "", i, "{}", ""), r, wallNanos) }

	@Test
	fun `the calls of a dropped last reply are lost and not legal, the earlier ones keep their judgement`() {
		val passing = { tool: String, _: JsonObject, result: String? ->
			TrialJudge.Judged(tool, emptyMap(), true, true, null, true, result)
		}

		val calls = V2TrialRunner.toolCalls(exchanges(listOf(noOp(), noOp("Done."))), DEADLINE_NANOS, false, passing)

		assertThat(calls.map { it.lost }, name = "lost").isEqualTo(listOf(false, true))
		assertThat(calls.map { it.legal }, name = "legal").isEqualTo(listOf(true, false))
	}

	@Test
	fun `a cycle with a cut reply is not failed, a cycle at the iteration cap is`() {
		val cut = TimeoutNoOpCause.THINKING_TRUNCATED
		val cap = TimeoutNoOpCause.ITERATIONS_EXHAUSTED

		assertThat(failedAt(noOpRecord(cut)), name = "cut, nothing emitted").isEqualTo(false)
		assertThat(failedAt(emittedRecord(SilentCycleCause.THINKING_TRUNCATED)), name = "cut after an emission")
			.isEqualTo(false)
		assertThat(failedAt(noOpRecord(cap)), name = "cap, nothing emitted").isEqualTo(true)
		assertThat(failedAt(emittedRecord(SilentCycleCause.ITERATIONS_EXHAUSTED)), name = "cap after an emission")
			.isEqualTo(true)
	}

	@Test
	fun `a record of a cycle without an inference does not mark its tick`() {
		val breakerOpen = noOpRecord(TimeoutNoOpCause.CIRCUIT_OPEN, latencyMs = null)

		assertThat(failedAt(breakerOpen), name = "no inference").isNull()
		assertThat(failedAt(breakerOpen, noOpRecord(TimeoutNoOpCause.NO_TOOL_CALL)), name = "then a real cycle")
			.isEqualTo(false)
	}

	/** What [V2TrialRun.noteCycle] holds for one tick after [records], in order. */
	private fun failedAt(vararg records: TickRecord): Boolean? {
		val failures = mutableMapOf<Long, Boolean>()
		records.forEach { V2TrialRun.noteCycle(failures, 1L, it) }
		return failures[1L]
	}

	private fun noOpRecord(
		cause: TimeoutNoOpCause,
		latencyMs: Long? = 5L
	) = TickRecord(TickOutcome.TIMEOUT_NOOP, 0.0, timeoutNoOpCause = cause, latencyMs = latencyMs)

	private fun emittedRecord(cause: SilentCycleCause) =
		TickRecord(TickOutcome.LLM_ACTIONS, 0.0, latencyMs = 5L, failedAfterEmissionCause = cause)

	@Test
	fun `only a last reply to a tool result with text and calls inside the deadline drops its calls`() {
		assertThat(drops(listOf(noOp(), noOp("Done.")), 0L), name = "text and a call").isTrue()
		assertThat(drops(listOf(noOp(), noOp(" ")), 0L), name = "blank text and a call").isTrue()
		assertThat(drops(listOf(noOp(), noOp()), 0L), name = "a call only: the iteration cap").isFalse()
		assertThat(drops(listOf(noOp(), CorpusScript.DONE_REPLY), 0L), name = "text only").isFalse()
		assertThat(drops(listOf(noOp(), noOp("Done.")), 0L, true), name = "a failed cycle").isFalse()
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
		const val MORE_THAN_THE_CAP = 40
	}
}
