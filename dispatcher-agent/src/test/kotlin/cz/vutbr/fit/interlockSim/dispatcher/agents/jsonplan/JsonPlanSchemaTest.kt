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

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * The JSON-plan schema is derived from the V2 tool surface (Issue #1632, criterion "the schema is generated from the
 * V2 surface; a test fails if a V2 tool has no schema entry or the arguments differ"): one source, so the `format`
 * of the JSON-plan mode and the tools of the tool-calling mode cannot drift.
 */
class JsonPlanSchemaTest {
	private val tools: List<DomainTool> =
		ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())

	private val schema: JsonObject = JsonPlanSchema.of(tools, maxActions = 3)

	private val entries: List<JsonObject> by lazy {
		schema["properties"]!!
			.jsonObject["actions"]!!
			.jsonObject["items"]!!
			.jsonObject["anyOf"]!!
			.jsonArray
			.map { it.jsonObject }
	}

	private fun nameOf(entry: JsonObject): String =
		entry["properties"]!!
			.jsonObject[JsonPlanSchema.ACTION_KEY]!!
			.jsonObject["enum"]!!
			.jsonArray
			.single()
			.jsonPrimitive.content

	@Test
	fun `every V2 tool has exactly one schema entry, in the surface's order`() {
		assertThat(entries.map(::nameOf)).isEqualTo(ToolSurface.V2.toolNames)
	}

	@Test
	fun `each entry carries exactly its tool's arguments with their types and required flags`() {
		tools.forEach { tool ->
			val entry = entries.single { nameOf(it) == tool.name }
			val properties = entry["properties"]!!.jsonObject
			assertThat(properties.keys.toList(), name = tool.name)
				.isEqualTo(listOf(JsonPlanSchema.ACTION_KEY) + tool.parameters.map { it.name })
			tool.parameters.forEach { parameter ->
				val expected =
					when (parameter.type) {
						DomainToolParameterType.Boolean -> "boolean"
						else -> "string"
					}
				assertThat(properties[parameter.name]!!.jsonObject["type"]!!.jsonPrimitive.content, name = parameter.name)
					.isEqualTo(expected)
			}
			val required = entry["required"]!!.jsonArray.map { it.jsonPrimitive.content }
			assertThat(required, name = "${tool.name} required")
				.isEqualTo(listOf(JsonPlanSchema.ACTION_KEY) + tool.parameters.filter { it.required }.map { it.name })
		}
	}

	@Test
	fun `one answer is an optional reason and at most maxActionsPerTick actions`() {
		val properties = schema["properties"]!!.jsonObject
		assertThat(properties.keys.toList()).isEqualTo(listOf(JsonPlanSchema.REASON_KEY, JsonPlanSchema.ACTIONS_KEY))
		assertThat(properties[JsonPlanSchema.ACTIONS_KEY]!!.jsonObject["maxItems"]!!.jsonPrimitive.int).isEqualTo(3)
		val required = schema["required"]!!.jsonArray.map { it.jsonPrimitive.content }
		assertThat(required).isEqualTo(listOf(JsonPlanSchema.ACTIONS_KEY))
	}
}
