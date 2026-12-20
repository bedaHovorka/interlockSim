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
import assertk.assertions.isNull
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** A test that runs once in each tool mode with a result line per call: the two modes the judge reads results in. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ParameterizedTest
@EnumSource(value = ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
private annotation class InEachToolMode

/**
 * The trial judge charges each call with its own tool result line, never with the block of its reply (Issue #1722):
 * a refused `set_route` next to a `no_op` must not make the `no_op` carry the refusal, nor the refusal's size cap
 * the whole block. The results match the calls by position, so every case gives each position its own result:
 * a swapped, shifted or reused result, or a match by tool name, fails one of them.
 */
@DisplayName("The V2 trial judge attributes one result line to each call of a reply (Issue #1722)")
class V2TrialRunnerAttributionTest : DispatcherKoinTestBase() {
	/** Answers the target cycle's first turn with the calls [calls] builds in one reply, then ends the cycle. */
	private class OneReply(
		private val calls: (ChatTurn) -> List<String>
	) : ModelBackend {
		override fun chat(turn: ChatTurn): String =
			if (turn.turnInCycle == 0) CorpusScript.toolCallsReply(calls(turn), 1) else CorpusScript.DONE_REPLY
	}

	/**
	 * Runs one reply of [calls] and expects, per call in order, a result line of its own tool that holds the text of
	 * [expected] (tool name to a part of the result), exactly one result line per call, and no defect.
	 */
	private fun assertAttribution(
		mode: ToolMode,
		calls: (ChatTurn) -> List<String>,
		vararg expected: Pair<String, String>
	) {
		val record = V2TrialRunner(toolMode = mode, track = { it.tracked() }).trial(ENTRY, OneReply(calls))

		assertThat(record.runFailure, name = "run failure").isNull()
		val tools = expected.map { it.first }
		assertThat(record.calls.map { it.tool }, name = "tools").containsExactly(*tools.toTypedArray())
		record.calls.zip(expected).forEachIndexed { index, (call, want) ->
			val (tool, part) = want
			val name = "call ${index + 1} ($tool)"
			assertThat(call.result.orEmpty(), name = name).startsWith("Tool $tool returned")
			assertThat(call.result.orEmpty(), name = name).contains(part)
			assertThat(RESULT_LINE.findAll(call.result.orEmpty()).count(), name = "$name result lines").isEqualTo(1)
		}
		assertThat(record.defects(), name = "defects").isEmpty()
	}

	@InEachToolMode
	fun `a refused set_route and a no_op give one result line each and no defect`(mode: ToolMode) =
		assertAttribution(mode, { listOf(REFUSED_SET_ROUTE, NO_OP) }, SET_ROUTE to REFUSED, NO_OP_TOOL to "")

	@InEachToolMode
	fun `the k-th call of one tool gets the k-th result line`(mode: ToolMode) =
		assertAttribution(
			mode,
			{ listOf(acceptedSetRoute(it), NO_OP, REFUSED_SET_ROUTE) },
			SET_ROUTE to ACCEPTED,
			NO_OP_TOOL to "",
			SET_ROUTE to REFUSED
		)

	@InEachToolMode
	fun `a no_op before a set_route still gets the first result line`(mode: ToolMode) =
		assertAttribution(mode, { listOf(NO_OP, acceptedSetRoute(it)) }, NO_OP_TOOL to "", SET_ROUTE to ACCEPTED)

	@InEachToolMode
	fun `a reply of one call gets its one result line`(mode: ToolMode) =
		assertAttribution(mode, { listOf(REFUSED_SET_ROUTE) }, SET_ROUTE to REFUSED)

	/** A `set_route` of the active train to its next section, the one route the cycle message names as helpful. */
	private fun acceptedSetRoute(turn: ChatTurn): String {
		val (train, target) =
			checkNotNull(CorpusScript.nextHop(turn.cycleMessage)) {
				"no active train with a next `set_route` target in the cycle message: did the prompt wording change?"
			}
		return CorpusScript.call(SET_ROUTE, "train" to train, "target" to target)
	}

	private companion object {
		val ENTRY by lazy { V2TrialCorpus.load().first { it.targetTool == "set_route" } }
		val RESULT_LINE = Regex("""Tool \w+ returned""")
		const val SET_ROUTE = "set_route"
		const val NO_OP_TOOL = "no_op"
		const val ACCEPTED = "returned: accepted"
		const val REFUSED = "REFUSED (UNKNOWN_TRAIN"
		val REFUSED_SET_ROUTE = CorpusScript.call(SET_ROUTE, "train" to "Train #999999", "target" to "nowhere")
		val NO_OP = CorpusScript.call(NO_OP_TOOL, "reason" to "wait")
	}
}
