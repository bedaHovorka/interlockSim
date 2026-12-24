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
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatExchange
import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatTurn
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test

/**
 * What one model call leaves in the trial file (Issue #1804): the reply's text, and its written calls, judged in
 * `content` and counted apart in `thinking` for the function forms.
 */
class OllamaCallFactsTest {
	private val tools = ToolSurface.V2.toolNames

	private fun exchange(
		content: String,
		thinking: String
	) = ChatExchange(
		ChatTurn(1L, "cycle", 0, """{"messages":[]}""", "cycle"),
		JsonObject(
			mapOf(
				"message" to
					JsonObject(mapOf("content" to JsonPrimitive(content), "thinking" to JsonPrimitive(thinking)))
			)
		).toString()
	)

	@Test
	fun `the reply text is kept`() {
		val facts = OllamaCallFacts.of(exchange("Done.", "I wait."), tools)

		assertThat(facts.content).isEqualTo("Done.")
		assertThat(facts.thinking).isEqualTo("I wait.")
	}

	@Test
	fun `a function-form call in the thinking is counted apart and is no leak`() {
		val facts =
			OllamaCallFacts.of(exchange("set_route(Train #1, k1)", "approve_train(Train #2)"), tools)

		assertThat(facts.leaks).containsExactly("set_route")
		assertThat(facts.thinkingCalls).containsExactly("approve_train")
	}

	@Test
	fun `a JSON-form call in the thinking is a leak as before`() {
		val facts = OllamaCallFacts.of(exchange("Done.", """set_route {"train": "Train #1"}"""), tools)

		assertThat(facts.leaks).containsExactly("set_route")
		assertThat(facts.thinkingCalls).isEmpty()
	}

	@Test
	fun `JSON-plan content is the answer, so it is not judged`() {
		val facts =
			OllamaCallFacts.of(exchange("set_route(Train #1, k1)", ""), tools, contentLeaks = false)

		assertThat(facts.leaks).isEmpty()
		assertThat(facts.content).isEqualTo("set_route(Train #1, k1)")
	}
}
