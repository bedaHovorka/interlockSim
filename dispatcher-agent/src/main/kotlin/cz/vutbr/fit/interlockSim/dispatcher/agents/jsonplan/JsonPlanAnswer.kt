/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan

import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameter
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * One parsed answer of the JSON-plan mode (Issue #1632): its actions in answer order, each a tool of the surface
 * with the arguments the model gave.
 *
 * [parse] is strict and all-or-nothing: an answer that is no JSON object, has no action list, or has one entry that
 * names no tool of the surface, lacks a required argument (a JSON null for it included), carries a key its tool does
 * not have (also with a null value) or a value of another JSON type than its schema type, is unparseable as a whole, so nothing of it
 * acts (the issue's "an unparseable answer is a silent cycle; nothing acts", with no repair call). The failure is a
 * [SerializationException], which `InferenceFailureClassifier` names `PARSE_ERROR`.
 */
internal class JsonPlanAnswer(
	val actions: List<Action>
) {
	/** One action: [tool] called with [args] (strings, numbers as their JSON text, booleans for boolean parameters). */
	class Action(
		val tool: DomainTool,
		val args: Map<String, Any?>
	)

	companion object {
		/**
		 * Parses [content] against [tools].
		 *
		 * @throws SerializationException when the answer is unparseable (see the class KDoc)
		 */
		fun parse(
			content: String,
			tools: List<DomainTool>
		): JsonPlanAnswer {
			val root = Json.parseToJsonElement(content) as? JsonObject ?: unparseable("the answer is no JSON object")
			val list =
				root[JsonPlanSchema.ACTIONS_KEY] as? JsonArray
					?: unparseable("the answer has no '${JsonPlanSchema.ACTIONS_KEY}' list")
			val byName = tools.associateBy { it.name }
			return JsonPlanAnswer(list.map { actionOf(it, byName) })
		}

		private fun actionOf(
			element: JsonElement,
			tools: Map<String, DomainTool>
		): Action {
			val entry = element as? JsonObject ?: unparseable("an action is no JSON object")
			val name = (entry[JsonPlanSchema.ACTION_KEY] as? JsonPrimitive)?.content ?: unparseable("an action names no tool")
			val tool = tools[name] ?: unparseable("'$name' is no tool of this surface")
			val parameters = tool.parameters.associateBy { it.name }
			val args =
				buildMap {
					entry.forEach { (key, value) ->
						if (key == JsonPlanSchema.ACTION_KEY) return@forEach
						// Every key is checked first, also one with a null value (`"foo": null` is an unknown key).
						val parameter = parameters[key] ?: unparseable("'$name' has no argument '$key'")
						// A JSON null is an argument left out (`"via": null`); for a required argument it is a missing
						// one, rejected below.
						if (value is JsonNull) return@forEach
						put(key, valueOf(name, parameter, value))
					}
				}
			tool.parameters.firstOrNull { it.required && it.name !in args }?.let {
				unparseable("'$name' lacks its argument '${it.name}'")
			}
			return Action(tool, args)
		}

		/**
		 * The value of [parameter], type-strict against the type [JsonPlanSchema] publishes for it: a JSON string for
		 * a string (an enum: one of its entries), a JSON boolean for a boolean, a JSON number for an integer (whole)
		 * or a float. Any other JSON type, a quoted `"true"` or a quoted number included, rejects the answer. Numbers
		 * keep their JSON text, as the tools have always received them.
		 */
		private fun valueOf(
			name: String,
			parameter: DomainToolParameter,
			value: JsonElement
		): Any {
			val primitive = value as? JsonPrimitive
			val bare = primitive?.takeUnless { it.isString }
			val accepted: Any? =
				when (val type = parameter.type) {
					DomainToolParameterType.String -> {
						primitive?.takeIf { it.isString }?.content
					}

					is DomainToolParameterType.Enum -> {
						primitive?.takeIf { it.isString && it.content in type.entries }?.content
					}

					DomainToolParameterType.Boolean -> {
						bare?.booleanOrNull
					}

					DomainToolParameterType.Integer -> {
						bare?.takeIf { it.longOrNull != null }?.content
					}

					DomainToolParameterType.Float -> {
						bare?.takeIf { it.doubleOrNull != null }?.content
					}

					is DomainToolParameterType.List -> {
						null
					}
				}
			return accepted
				?: unparseable("'$name' argument '${parameter.name}' does not match ${JsonPlanSchema.typeOf(parameter.type)}")
		}

		private fun unparseable(reason: String): Nothing =
			throw SerializationException("Unparseable JSON-plan answer: $reason")
	}
}
