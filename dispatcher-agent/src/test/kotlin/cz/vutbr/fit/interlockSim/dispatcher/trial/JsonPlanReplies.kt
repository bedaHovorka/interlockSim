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
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
	 * The actions of the plan in the reply body [replyBody] (tool name and argument values as text), or `null` when the
	 * answer is no plan object with an `actions` list of action objects that name a tool.
	 */
	fun actionsOf(replyBody: String): List<Pair<String, Map<String, String>>>? =
		runCatching {
			val content =
				Json
					.parseToJsonElement(replyBody)
					.jsonObject
					.getValue("message")
					.jsonObject
					.getValue("content")
					.jsonPrimitive
					.content
			val plan = Json.parseToJsonElement(content) as JsonObject
			(plan.getValue(JsonPlanSchema.ACTIONS_KEY) as JsonArray).map { element ->
				val action = element as JsonObject
				val tool = (action.getValue(JsonPlanSchema.ACTION_KEY) as JsonPrimitive).content
				tool to
					action
						.filterKeys { it != JsonPlanSchema.ACTION_KEY }
						.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull ?: v.toString() }
			}
		}.getOrNull()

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
