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
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/** The `replies.jsonl` lines of the live trial check (Issue #1804): one per model call, with the reply's text. */
class V2TrialRepliesTest {
	@Test
	fun `each model call of a trial is one line with tool, step, turn, content, thinking and tool calls`() {
		val entry = CorpusEntry("cervenyUjezdAI", CorpusScript.SCRIPT_ID, 0L, 4L, 8.0, "set_route", "0")
		val call = """{"function":{"name":"no_op","arguments":{}}}"""
		val exchanges =
			listOf(
				ChatExchange(
					ChatTurn(4L, "cycle", 0, "{}", "cycle"),
					"""{"message":{"content":"","thinking":"hm","tool_calls":[$call]}}"""
				),
				ChatExchange(ChatTurn(4L, "cycle", 1, "{}", "x"), """{"message":{"content":"set_route(Train #1, k1)"}}""")
			)

		val lines =
			V2TrialLiveCheck
				.replyLines(TrialRecord(entry, true, emptyList(), exchanges = exchanges))
				.map { Json.parseToJsonElement(it).jsonObject }

		assertThat(lines).hasSize(2)
		assertThat(lines.map { it.getValue("turn").jsonPrimitive.content }).isEqualTo(listOf("0", "1"))
		assertThat(
			lines
				.first()
				.getValue("tool")
				.jsonPrimitive.content
		).isEqualTo("set_route")
		assertThat(
			lines
				.first()
				.getValue("step")
				.jsonPrimitive.content
		).isEqualTo("4")
		assertThat(
			lines
				.first()
				.getValue("thinking")
				.jsonPrimitive.content
		).isEqualTo("hm")
		assertThat(lines.first().getValue("tool_calls").jsonArray).hasSize(1)
		assertThat(
			lines
				.last()
				.getValue("content")
				.jsonPrimitive.content
		).isEqualTo("set_route(Train #1, k1)")
		assertThat(lines.last().getValue("tool_calls").jsonArray).hasSize(0)
	}
}
