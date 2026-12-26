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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The leak detector of the acceptance test (Issue #1631 item 2; the function forms: Issue #1804): a call *written* into
 * the reply text, i.e. the model wrote the call instead of making it. A written call is a tool name of the surface
 * followed by one of three things:
 *
 * 1. a JSON object. Between the name and the object only quotes, a colon, a comma, an opening parenthesis, white space
 *    and an `arguments` or `parameters` key may stand, so `set_route({"train": …})`, `set_route {"train": …}` and
 *    `{"name": "set_route", "arguments": {…}}` count;
 * 2. named arguments in parentheses: `set_route(train="Train #2", target="w31")`;
 * 3. positional arguments in parentheses whose first is a train name, a route id or a number: `set_route(Train #9, w33)`.
 *
 * A sentence that names a tool does not count, nor do `no_op()` or the `approve_train(trainId)` of the cycle message.
 * Form 1 is judged in `content` and `thinking`; forms 2 and 3 fail a trial only in `content` and are counted apart in
 * `thinking` ([OllamaCallFacts]).
 */
object LeakDetector {
	/** The written calls of all three forms in [text]: the tool name of each, in order; empty for `null`. */
	fun leaks(
		text: String?,
		tools: Collection<String>
	): List<String> = inOrder(jsonCalls(text, tools) + functionCalls(text, tools))

	/** The written calls of the JSON form (1) in [text]. */
	fun jsonLeaks(
		text: String?,
		tools: Collection<String>
	): List<String> = inOrder(jsonCalls(text, tools))

	/** The written calls of the two function forms (2 and 3) in [text]. */
	fun functionLeaks(
		text: String?,
		tools: Collection<String>
	): List<String> = inOrder(functionCalls(text, tools))

	/** The tool names of [calls] (start index to name) in text order, one per start. */
	private fun inOrder(calls: List<Pair<Int, String>>): List<String> =
		calls.distinctBy { it.first }.sortedBy { it.first }.map { it.second }

	private fun jsonCalls(
		text: String?,
		tools: Collection<String>
	): List<Pair<Int, String>> {
		if (text.isNullOrEmpty()) return emptyList()
		val start = Regex("""\b(${alternation(tools)})\b$GAP\{""")
		return start
			.findAll(text)
			.filter { isJsonObjectAt(text, it.range.last) }
			.map { it.range.first to it.groupValues[1] }
			.toList()
	}

	private fun functionCalls(
		text: String?,
		tools: Collection<String>
	): List<Pair<Int, String>> {
		if (text.isNullOrEmpty()) return emptyList()
		val names = alternation(tools)
		val named = Regex("""\b($names)\b\s*\(\s*\w+\s*=\s*[^)\n]+\)""")
		val positional = Regex("""\b($names)\b\s*\(\s*["']?(Train #\d+|R\d+|\d+)\b[^)\n]*\)""")
		return (named.findAll(text) + positional.findAll(text)).map { it.range.first to it.groupValues[1] }.toList()
	}

	private fun alternation(tools: Collection<String>): String = tools.joinToString("|") { Regex.escape(it) }

	/** Whether a balanced JSON object starts at [from] in [text]. */
	private fun isJsonObjectAt(
		text: String,
		from: Int
	): Boolean {
		var depth = 0
		var inString = false
		var escaped = false
		for (i in from until text.length) {
			val c = text[i]
			when {
				escaped -> {
					escaped = false
				}

				c == '\\' && inString -> {
					escaped = true
				}

				c == '"' -> {
					inString = !inString
				}

				inString -> {
					Unit
				}

				c == '{' -> {
					depth++
				}

				c == '}' -> {
					depth--
					if (depth == 0) {
						return runCatching { Json.parseToJsonElement(text.substring(from, i + 1)) is JsonObject }
							.getOrDefault(false)
					}
				}
			}
		}
		return false
	}

	private const val GAP = """(?:["'\s:,(]|arguments|parameters)*"""
}
