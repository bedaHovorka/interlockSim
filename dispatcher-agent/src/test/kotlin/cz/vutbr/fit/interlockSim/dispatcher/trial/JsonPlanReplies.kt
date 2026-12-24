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

import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageRenderer
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanAnswer
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanSchema
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaReplyObserver
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The reply side of a JSON-plan trial (Issues #1632 and #1631): reading the plan of an Ollama reply body, writing a
 * scripted plan reply, and mapping a JSON-plan cycle message to its tool-calling form for the corpus hash.
 */
object JsonPlanReplies {
	/** A reply whose plan does nothing: the cycles after a JSON-plan trial's judged one. */
	val EMPTY_PLAN_REPLY: String = reply(emptyList())

	/**
	 * The actions of the plan in the reply body [replyBody], each its tool name and its raw argument object (the action
	 * object without [JsonPlanSchema.ACTION_KEY]), or `null` when the production parser refuses the answer
	 * ([JsonPlanAnswer.parse] against the V2 tools, as [JsonPlanDispatchAgent] parses it): an answer that does not act
	 * in production is no plan here either, so no stringified argument can make it pass. The production cut gate
	 * applies too: a reply whose `done_reason` is [OllamaReplyObserver.DONE_REASON_LENGTH] acts on nothing in
	 * [JsonPlanDispatchAgent] no matter how valid its plan is, so it is no plan here either (the trial the harness
	 * reads from it is a finished answer that made no call).
	 */
	fun actionsOf(replyBody: String): List<Pair<String, JsonObject>>? {
		if (doneReasonOf(replyBody) == OllamaReplyObserver.DONE_REASON_LENGTH) return null
		val content = contentOf(replyBody) ?: return null
		try {
			JsonPlanAnswer.parse(content, V2_TOOLS)
		} catch (_: SerializationException) {
			return null
		}
		val plan = Json.parseToJsonElement(content).jsonObject
		return plan.getValue(JsonPlanSchema.ACTIONS_KEY).jsonArray.map { element ->
			val action = element.jsonObject
			action.getValue(JsonPlanSchema.ACTION_KEY).jsonPrimitive.content to
				JsonObject(action.filterKeys { it != JsonPlanSchema.ACTION_KEY })
		}
	}

	/** The `message.content` text of the reply body [replyBody], or `null` when it has none. */
	private fun contentOf(replyBody: String): String? =
		runCatching {
			Json
				.parseToJsonElement(replyBody)
				.jsonObject["message"]
				?.jsonObject
				?.get("content")
				?.jsonPrimitive
				?.contentOrNull
		}.getOrNull()

	/**
	 * The `done_reason` of the reply body [replyBody], as the production cut gate reads it ([JsonPlanDispatchAgent]), or
	 * `null` when the body has no such string.
	 */
	private fun doneReasonOf(replyBody: String): String? =
		runCatching {
			Json
				.parseToJsonElement(replyBody)
				.jsonObject["done_reason"]
				?.jsonPrimitive
				?.contentOrNull
		}.getOrNull()

	/** The V2 tools the JSON-plan agent parses an answer against (the production surface, as `KoogAgentFactory` builds it). */
	private val V2_TOOLS: List<DomainTool> =
		ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())

	/** An Ollama reply body whose content is the plan of [actions]. */
	fun reply(actions: List<Pair<String, Map<String, String>>>): String {
		val plan =
			buildJsonObject {
				put("reason", "scripted")
				put(
					JsonPlanSchema.ACTIONS_KEY,
					buildJsonArray {
						actions.forEach { (tool, args) ->
							add(
								buildJsonObject {
									put(JsonPlanSchema.ACTION_KEY, tool)
									args.forEach { (k, v) -> put(k, v) }
								}
							)
						}
					}
				)
			}
		return buildJsonObject {
			put("model", "scripted")
			put(
				"message",
				buildJsonObject {
					put("role", "assistant")
					put("content", plan.toString())
				}
			)
			put("done", true)
			put("done_reason", "stop")
			put("prompt_eval_count", SCRIPTED_PROMPT_EVAL_COUNT)
			put("eval_count", SCRIPTED_EVAL_COUNT)
		}.toString()
	}

	/** [message] with the JSON-plan closing line replaced by the tool-calling one (the corpus hashes that form). */
	fun toolCallingForm(message: String): String =
		message.replace(JsonPlanAgentService.CLOSING_LINE, CycleMessageRenderer.TOOL_CALLING_CLOSING_LINE)

	/** The result text of the first line under the previous answer's results header of [message], or `null`. */
	fun firstResultLine(message: String): String? =
		message
			.substringAfter(JsonPlanDispatchAgent.RESULTS_HEADER + "\n", "")
			.lineSequence()
			.firstOrNull { it.startsWith("- ") }
			?.substringAfter("): ", "")
			?.takeIf { it.isNotEmpty() }

	private const val SCRIPTED_PROMPT_EVAL_COUNT = 900
	private const val SCRIPTED_EVAL_COUNT = 20
}
