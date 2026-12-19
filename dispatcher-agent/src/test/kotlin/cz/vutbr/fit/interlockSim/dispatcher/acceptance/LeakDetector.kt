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
 * The leak detector of the acceptance test (Issue #1631 item 2): a call *leaked* into `content` or `thinking` is a tool
 * name of the surface followed by a JSON object, i.e. the model wrote the call as text instead of making it. Between
 * the name and the object only quotes, a colon, a comma, an opening parenthesis, white space and an `arguments` or
 * `parameters` key may stand, so `set_route({"train": …})`, `set_route {"train": …}` and
 * `{"name": "set_route", "arguments": {…}}` count, and a sentence that names a tool does not.
 */
object LeakDetector {
	/** The leaked calls in [text]: the tool name of each, in order; empty for a clean text or `null`. */
	fun leaks(
		text: String?,
		tools: Collection<String>
	): List<String> {
		if (text.isNullOrEmpty()) return emptyList()
		val names = tools.joinToString("|") { Regex.escape(it) }
		val start = Regex("""\b($names)\b$GAP\{""")
		return start
			.findAll(text)
			.filter { isJsonObjectAt(text, it.range.last) }
			.map { it.groupValues[1] }
			.toList()
	}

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
				escaped -> escaped = false
				c == '\\' && inString -> escaped = true
				c == '"' -> inString = !inString
				inString -> Unit
				c == '{' -> depth++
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
