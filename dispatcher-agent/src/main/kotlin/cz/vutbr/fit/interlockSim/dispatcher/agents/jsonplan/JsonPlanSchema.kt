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
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The `format` schema of the JSON-plan mode (Issue #1632), derived from the tools of the run's surface, so the answer
 * format and the tools of the tool-calling mode have one source and cannot drift (`JsonPlanSchemaTest`).
 *
 * One answer per cycle: an optional short [REASON_KEY] and a list of at most `maxActionsPerTick` [ACTIONS_KEY]. Each
 * action is one tool call: [ACTION_KEY] names the tool, and the tool's own parameters sit beside it with their types
 * and required flags (`{"action":"set_route","train":"T1","target":"S5"}`). An entry admits no other key.
 */
object JsonPlanSchema {
	/** The key of the answer's short reason. */
	const val REASON_KEY: String = "reason"

	/** The key of the answer's action list. */
	const val ACTIONS_KEY: String = "actions"

	/** The key that names an action's tool. */
	const val ACTION_KEY: String = "action"

	/** The schema of an answer over [tools], with at most [maxActions] actions. */
	fun of(
		tools: List<DomainTool>,
		maxActions: Int
	): JsonObject =
		buildJsonObject {
			put("type", "object")
			putJsonObject("properties") {
				putJsonObject(REASON_KEY) { put("type", "string") }
				putJsonObject(ACTIONS_KEY) {
					put("type", "array")
					put("maxItems", maxActions)
					putJsonObject("items") {
						putJsonArray("anyOf") { tools.forEach { add(entryOf(it)) } }
					}
				}
			}
			putJsonArray("required") { add(ACTIONS_KEY) }
		}

	private fun entryOf(tool: DomainTool): JsonObject =
		buildJsonObject {
			put("type", "object")
			putJsonObject("properties") {
				putJsonObject(ACTION_KEY) {
					put("type", "string")
					putJsonArray("enum") { add(tool.name) }
				}
				tool.parameters.forEach { put(it.name, typeOf(it.type)) }
			}
			putJsonArray("required") {
				add(ACTION_KEY)
				tool.parameters.filter { it.required }.forEach { add(it.name) }
			}
			put("additionalProperties", false)
		}

	/** The schema of one argument of [type]; `JsonPlanAnswer` names it when a value has another type. */
	internal fun typeOf(type: DomainToolParameterType): JsonObject =
		buildJsonObject {
			when (type) {
				DomainToolParameterType.String -> {
					put("type", "string")
				}

				DomainToolParameterType.Integer -> {
					put("type", "integer")
				}

				DomainToolParameterType.Float -> {
					put("type", "number")
				}

				DomainToolParameterType.Boolean -> {
					put("type", "boolean")
				}

				is DomainToolParameterType.Enum -> {
					put("type", "string")
					putJsonArray("enum") { type.entries.forEach { add(JsonPrimitive(it)) } }
				}

				is DomainToolParameterType.List -> {
					put("type", "array")
					put("items", typeOf(type.itemsType))
				}
			}
		}
}
