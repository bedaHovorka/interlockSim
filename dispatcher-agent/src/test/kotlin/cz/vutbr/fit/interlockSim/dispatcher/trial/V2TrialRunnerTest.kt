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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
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

		assertThat(record.runFailure, name = "run failure").isNull()
		assertThat(record.calls.map { it.tool }).containsExactly("set_route", "no_op")
		val (refused, noOp) = record.calls
		assertThat(refused.result, name = "set_route result").isNotNull().contains("REFUSED (UNKNOWN_TRAIN")
		assertThat(noOp.result.orEmpty(), name = "no_op result").contains("Tool no_op returned")
		assertThat(noOp.result.orEmpty(), name = "no_op result").doesNotContain("REFUSED")
	}

	@Test
	fun `two calls of one reply get the same results in the inlined and the native tool mode`() {
		val entry = corpus.first { it.targetTool == "approve_train" }

		val inlined = runner.trial(entry, RefusedAndApproved())
		val native =
			V2TrialRunner(toolMode = ToolMode.NATIVE_TOOL_RESULTS, track = { it.tracked() })
				.trial(entry, RefusedAndApproved())

		assertThat(inlined.calls.map { it.tool }).containsExactly("set_route", "approve_train")
		val (refused, approved) = inlined.calls
		assertThat(refused.result.orEmpty(), name = "set_route result").contains("REFUSED (UNKNOWN_TRAIN")
		assertThat(approved.result.orEmpty(), name = "approve_train result").startsWith("Tool approve_train returned:")
		assertThat(approved.legal, name = "approve_train: $approved").isTrue()
		assertThat(native.calls.map { it.result }, name = "native results").isEqualTo(inlined.calls.map { it.result })
		assertThat(native.calls).isEqualTo(inlined.calls)
		assertThat(native.defects(), name = "native defects").isEmpty()
	}

	@Test
	fun `a result that names another tool than its call is a defect`() {
		val swapped =
			TrialJudge.Judged(
				tool = "set_route",
				arguments = emptyMap(),
				inSurface = true,
				schemaValid = true,
				preCheckCode = null,
				legal = true,
				result = "Tool approve_train returned: emitted approve_train"
			)

		val defects = TrialRecord(corpus.first(), messageMatches = true, calls = listOf(swapped)).defects()

		assertThat(defects).containsExactly(
			"set_route: the result at its position names another tool: Tool approve_train returned: emitted approve_train"
		)
	}

	/** Answers the target cycle's first turn with a refused `set_route` and the approval of the first queued train. */
	private class RefusedAndApproved : ModelBackend {
		override fun chat(turn: ChatTurn): String {
			if (turn.turnInCycle != 0) return CorpusScript.DONE_REPLY
			val queued = checkNotNull(QUEUED.find(turn.cycleMessage)) { "no queued train in the cycle message" }
			return CorpusScript.toolCallsReply(
				listOf(
					CorpusScript.call("set_route", "train" to "Train #999999", "target" to "nowhere"),
					CorpusScript.call("approve_train", "trainId" to queued.groupValues[1])
				),
				1
			)
		}
	}

	@Test
	fun `replayed emergency cancels each reach the drain once and raise no defect`() {
		val (entry, routes) =
			corpus
				.filter { it.targetTool == "cancel_route" }
				.firstNotNullOf { e -> routesAt(e).takeIf { it.size >= 2 }?.let { e to it.take(2) } }
		val record = runner.trial(entry, EmergencyCancels(routes))
		assertThat(record.calls.map { it.legal }, name = "legal calls: ${record.calls}").containsExactly(true, true)

		val replay = checkNotNull(runner.replay(record).replay)

		assertThat(replay.runFailure, name = "replay run failure").isNull()
		assertThat(replay.emergencies, name = "emergency completions").isEqualTo(2)
		assertThat(replay.defects, name = "replay defects").isEmpty()
	}

	/** The route ids of YOUR ROUTES in the cycle message of [entry]'s step. */
	private fun routesAt(entry: CorpusEntry): List<String> {
		var routes = emptyList<String>()
		runner.trial(
			entry,
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String {
					if (turn.turnInCycle == 0) routes = ROUTE.findAll(turn.cycleMessage).map { it.groupValues[1] }.toList()
					return CorpusScript.DONE_REPLY
				}
			}
		)
		return routes
	}

	/** One `cancel_route(route, emergency = true)` per turn for each of [routes], then the end of the cycle. */
	private class EmergencyCancels(
		private val routes: List<String>
	) : ModelBackend {
		override fun chat(turn: ChatTurn): String =
			routes.getOrNull(turn.turnInCycle)?.let {
				CorpusScript.toolCallReply("cancel_route\u0000{\"route\":\"$it\",\"emergency\":true}", turn.turnInCycle + 1)
			} ?: CorpusScript.DONE_REPLY
	}

	private companion object {
		val QUEUED = Regex("""- (Train #\d+) \(queued\)""")
		val ROUTE = Regex("""^- (R\d+) """, RegexOption.MULTILINE)
	}
}
