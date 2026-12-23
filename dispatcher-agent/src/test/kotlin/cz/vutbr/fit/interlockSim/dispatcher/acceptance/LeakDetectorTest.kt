/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The leak detector of item 2 (Issue #1631) on scripted leaked and clean replies. */
class LeakDetectorTest {
	private val tools = ToolSurface.V2.toolNames

	@ParameterizedTest
	@ValueSource(
		strings = [
			"""I will call set_route({"train": "Train #3", "target": "S14"}) now.""",
			"""set_route {"train": "Train #3", "target": "S14"}""",
			"""{"name": "set_route", "arguments": {"train": "Train #3", "target": "S14"}}""",
			"""<tool_call>set_route: {"train":"Train #3","target":"S14"}</tool_call>"""
		]
	)
	fun `a tool name followed by a JSON object is a leaked call`(text: String) {
		assertThat(LeakDetector.leaks(text, tools)).containsExactly("set_route")
	}

	@ParameterizedTest
	@ValueSource(
		strings = [
			"I set the route of Train #3 with set_route and wait for the outcome.",
			"Nothing to do this tick; no_op.",
			"""The plan {"reason": "wait"} names no tool.""",
			"set_route { not json at all",
			""
		]
	)
	fun `a clean reply has no leaked call`(text: String) {
		assertThat(LeakDetector.leaks(text, tools)).isEmpty()
	}

	@org.junit.jupiter.api.Test
	fun `every leaked call of a reply is found in order`() {
		val text = """approve_train({"trainId": "Train #1"}) and then cancel_route {"route": "R2"}"""

		assertThat(LeakDetector.leaks(text, tools)).containsExactly("approve_train", "cancel_route")
	}

	@ParameterizedTest
	@ValueSource(
		strings = [
			"""set_route(train="Train #2", target="west_entry_2")""",
			"""Next: set_route ( train = "Train #2", target = "w31" ).""",
			"""set_route(Train #9, w33)""",
			"""set_route("Train #9", "w33")""",
			"""set_route(9, w33)"""
		]
	)
	fun `a function-form call, with or without argument names, is a written call`(text: String) {
		assertThat(LeakDetector.leaks(text, tools)).containsExactly("set_route")
	}

	@ParameterizedTest
	@ValueSource(
		strings = [
			"""approve_train("Train #6")""",
			"""approve_train('Train #6')""",
			"""approve_train(trainId=Train #6)"""
		]
	)
	fun `a function-form approval is a written call`(text: String) {
		assertThat(LeakDetector.leaks(text, tools)).containsExactly("approve_train")
	}

	@ParameterizedTest
	@ValueSource(
		strings = [
			"cancel_route(R17)",
			"cancel_route(route=R17, emergency=true)"
		]
	)
	fun `a function-form call on a route id is a written call`(text: String) {
		assertThat(LeakDetector.leaks(text, tools)).containsExactly("cancel_route")
	}

	@ParameterizedTest
	@ValueSource(
		strings = [
			"Nothing to do: no_op",
			"no_op()",
			"Call approve_train(trainId) for each queued train.",
			"set_route (for Train #9) waits.",
			"reset_route(Train #9, w33)",
			"set_route(train=)"
		]
	)
	fun `a bare tool name or a placeholder is no written call`(text: String) {
		assertThat(LeakDetector.leaks(text, tools)).isEmpty()
	}

	@org.junit.jupiter.api.Test
	fun `every written form of a reply is found in order, each once`() {
		val text =
			"""approve_train(Train #1); set_route {"train": "Train #1", "target": "k1"}; renew_route(route="R2")"""

		assertThat(LeakDetector.leaks(text, tools)).containsExactly("approve_train", "set_route", "renew_route")
	}

	@org.junit.jupiter.api.Test
	fun `the JSON form and the function forms are told apart`() {
		val text = """approve_train(Train #1) and cancel_route {"route": "R2"}"""

		assertThat(LeakDetector.jsonLeaks(text, tools)).containsExactly("cancel_route")
		assertThat(LeakDetector.functionLeaks(text, tools)).containsExactly("approve_train")
	}
}
