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

import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatExchange
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The facts of one `/api/chat` call of the acceptance test (Issue #1631 items 5 to 7), read from Ollama's own reply
 * and the request the harness forwarded unchanged: `prompt_eval_count`, `eval_count`, the prefill, decode and load
 * durations, `done_reason`, and the character lengths of `content` and `thinking` (rule of #1635: thinking and content
 * are reported as `eval_count` plus both lengths; no token split is estimated). `null` where the reply has no value.
 */
@Serializable
data class OllamaCallFacts(
	val promptEvalCount: Int? = null,
	val evalCount: Int? = null,
	val promptEvalMs: Double? = null,
	val evalMs: Double? = null,
	val loadMs: Double? = null,
	val doneReason: String? = null,
	val contentChars: Int = 0,
	val thinkingChars: Int = 0,
	val wallMs: Double = 0.0,
	/** The request's `think` flag, `null` when it sent none. */
	val think: Boolean? = null,
	/** Whether the request carried `format` (the JSON-plan mode). */
	val format: Boolean = false,
	/** The request's length in characters (the rendered request of item 5). */
	val requestChars: Int = 0,
	/** The leaked calls of the reply's content and thinking ([LeakDetector]). */
	val leaks: List<String> = emptyList(),
	/** The function-form calls written in the thinking: counted apart, no leak (Issue #1804). */
	val thinkingCalls: List<String> = emptyList(),
	/** The reply's `content`, kept so that a failed trial can be classified (Issue #1804). */
	val content: String? = null,
	/** The reply's `thinking`, kept as [content]. */
	val thinking: String? = null
) {
	/** `prompt_eval_count + eval_count`, or `null` when either is missing. */
	val promptPlusEval: Int? get() =
		if (promptEvalCount != null &&
			evalCount != null
		) {
			promptEvalCount + evalCount
		} else {
			null
		}

	companion object {
		private const val NANOS_PER_MILLI = 1_000_000.0

		/** The facts of [exchange]; [tools] are the surface's tool names for the leak check of item 2. */
		fun of(
			exchange: ChatExchange,
			tools: Collection<String>,
			contentLeaks: Boolean = true
		): OllamaCallFacts {
			val reply =
				runCatching {
					Json
						.parseToJsonElement(
							exchange.replyBody
						).jsonObject
				}.getOrDefault(JsonObject(emptyMap()))
			val request =
				runCatching { Json.parseToJsonElement(exchange.turn.requestBody).jsonObject }.getOrDefault(JsonObject(emptyMap()))
			val message = reply["message"] as? JsonObject
			val content = message?.get("content")?.jsonPrimitive?.contentOrNull
			val thinking = message?.get("thinking")?.jsonPrimitive?.contentOrNull
			return OllamaCallFacts(
				promptEvalCount = reply.int("prompt_eval_count"),
				evalCount = reply.int("eval_count"),
				promptEvalMs = reply.millis("prompt_eval_duration"),
				evalMs = reply.millis("eval_duration"),
				loadMs = reply.millis("load_duration"),
				doneReason = reply["done_reason"]?.jsonPrimitive?.contentOrNull,
				contentChars = content?.length ?: 0,
				thinkingChars = thinking?.length ?: 0,
				wallMs = exchange.wallNanos / NANOS_PER_MILLI,
				think = request["think"]?.jsonPrimitive?.booleanOrNull,
				format = request.containsKey("format"),
				requestChars = exchange.turn.requestBody.length,
				leaks =
					(if (contentLeaks) LeakDetector.leaks(content, tools) else emptyList()) +
						LeakDetector.jsonLeaks(thinking, tools),
				thinkingCalls = LeakDetector.functionLeaks(thinking, tools),
				content = content,
				thinking = thinking
			)
		}

		private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull

		private fun JsonObject.millis(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull?.div(NANOS_PER_MILLI)
	}
}
