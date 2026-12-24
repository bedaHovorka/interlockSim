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
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaReplyObserver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test

/**
 * The production cut gate of the JSON-plan trial parser (Issue #1832 review, Copilot thread): a reply the output-token
 * cap cut (`done_reason` `length`) acts on nothing in production ([JsonPlanDispatchAgent] reports the cut and runs no
 * tool), so [JsonPlanReplies.actionsOf] refuses it too, no matter how valid its plan is, and any other `done_reason`
 * parses as before.
 */
class JsonPlanRepliesTest {
	/** A scripted plan body (one `no_op`), as the harness's own transports send it. */
	private val plan = JsonPlanReplies.reply(listOf("no_op" to mapOf("reason" to "scripted")))

	@Test
	fun `a plan answer the output-token cap cut is no plan`() {
		assertThat(JsonPlanReplies.actionsOf(withDoneReason(OllamaReplyObserver.DONE_REASON_LENGTH))).isNull()
	}

	@Test
	fun `a parsed answer survives any reason other than the cut`() {
		assertThat(JsonPlanReplies.actionsOf(withDoneReason("stop"))).isNotNull()
		assertThat(JsonPlanReplies.actionsOf(withDoneReason("load"))).isNotNull()
		assertThat(JsonPlanReplies.actionsOf(withoutDoneReason())).isNotNull()
		assertThat(JsonPlanReplies.actionsOf(plan)).isNotNull()
	}

	@Test
	fun `the parsed actions keep the tool name and the arguments`() {
		val actions = JsonPlanReplies.actionsOf(plan)!!
		assertThat(actions.single().first).isEqualTo("no_op")
	}

	private fun withDoneReason(reason: String): String = rebuild { it["done_reason"] = JsonPrimitive(reason) }

	private fun withoutDoneReason(): String = rebuild { it.remove("done_reason") }

	private fun rebuild(change: (MutableMap<String, JsonElement>) -> Unit): String {
		val body = Json.parseToJsonElement(plan).jsonObject.toMutableMap()
		change(body)
		return JsonObject(body).toString()
	}
}
