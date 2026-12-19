/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import ai.koog.agents.core.agent.AIAgent
import ai.koog.prompt.llm.LLMCapability
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanSchema
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelFactory
import cz.vutbr.fit.interlockSim.dispatcher.executor.SeededOllamaJsonClient
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * `format` and `tools` never meet in one request (SP2c.13, Issue #836; since Issue #1632 the JSON-plan mode): the
 * failure mode would be silent quality degradation on `qwen2.5:7b-instruct` (SP2c.27 spike 2 finding, Issue #850).
 *
 * 1. **Model descriptors.** `OllamaModelFactory.toolCapableModel` declares [LLMCapability.Tools];
 *    `OllamaModelFactory.constrainedJsonCapableModel` does not, so it cannot drive Koog's tool-calling loop.
 * 2. **The JSON-plan path is no Koog agent.** [JsonPlanDispatchAgent] holds no Koog [AIAgent] (it builds its own
 *    `/api/chat` request through [SeededOllamaJsonClient]), and that request carries `format` and never `tools`.
 * 3. **The retired reference is gone.** `ConstrainedJsonEmissionStrategy` and its `EmissionStrategy` seam were
 *    deleted by Issue #1632; neither loads.
 *
 * @since Issue #836 (SP2c.13 — Goal 10 constrained-JSON A/B arm); rewritten for the JSON-plan mode in Issue #1632
 */
@DisplayName("format and tools never meet — tool-calling and JSON-plan are separate builds")
class ConstrainedJsonMutualExclusivityTest {
	// ── Model descriptor separation ───────────────────────────────────────────

	@Test
	@DisplayName("toolCapableModel declares LLMCapability.Tools")
	fun toolCapableModelHasToolsCapability() {
		val model = OllamaModelFactory.toolCapableModel("qwen2.5:7b-instruct", contextLength = 8192L)
		assertThat(model.capabilities).isNotNull().contains(LLMCapability.Tools)
	}

	@Test
	@DisplayName("constrainedJsonCapableModel does NOT declare LLMCapability.Tools")
	fun constrainedJsonModelLacksToolsCapability() {
		val model =
			OllamaModelFactory.constrainedJsonCapableModel("qwen2.5:7b-instruct", contextLength = 8192L)
		assertThat(model.capabilities).isNotNull().doesNotContain(LLMCapability.Tools)
	}

	@Test
	@DisplayName("constrainedJsonCapableModel still declares Schema.JSON.Basic")
	fun constrainedJsonModelHasJsonSchemaCapability() {
		val model =
			OllamaModelFactory.constrainedJsonCapableModel("qwen2.5:7b-instruct", contextLength = 8192L)
		assertThat(model.capabilities).isNotNull().contains(LLMCapability.Schema.JSON.Basic)
	}

	@Test
	@DisplayName("the two model builders produce descriptors with different capability sets")
	fun toolCallingAndConstrainedJsonModelsHaveDifferentCapabilities() {
		val toolModel = OllamaModelFactory.toolCapableModel("qwen2.5:7b-instruct", contextLength = 8192L)
		val jsonModel =
			OllamaModelFactory.constrainedJsonCapableModel("qwen2.5:7b-instruct", contextLength = 8192L)
		assertThat(toolModel.capabilities).isEqualTo((jsonModel.capabilities ?: emptyList()) + LLMCapability.Tools)
	}

	// ── The JSON-plan path ────────────────────────────────────────────────────

	@Test
	@DisplayName("JsonPlanDispatchAgent holds no Koog AIAgent")
	fun jsonPlanAgentHoldsNoKoogAgent() {
		val koogFields =
			JsonPlanDispatchAgent::class.java.declaredFields.filter { AIAgent::class.java.isAssignableFrom(it.type) }
		assertThat(koogFields).isEmpty()
	}

	@Test
	@DisplayName("the JSON-plan request carries format and no tools")
	fun jsonPlanRequestHasFormatAndNoTools() {
		val tools =
			ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())
		val body =
			Json
				.parseToJsonElement(
					SeededOllamaJsonClient.buildRequestBody(
						OllamaExecutorConfig(),
						"system",
						"user",
						JsonPlanSchema.of(tools, maxActions = 3),
						seed = 1L,
						think = true
					)
				).jsonObject
		assertThat(body.containsKey("format")).isTrue()
		assertThat(body.containsKey("tools")).isFalse()
	}

	// ── The retired reference ─────────────────────────────────────────────────

	@Test
	@DisplayName("ConstrainedJsonEmissionStrategy and EmissionStrategy are gone (Issue #1632)")
	fun retiredReferenceIsGone() {
		val loadable =
			listOf(
				"cz.vutbr.fit.interlockSim.dispatcher.ConstrainedJsonEmissionStrategy",
				"cz.vutbr.fit.interlockSim.dispatcher.agents.EmissionStrategy"
			).filter { runCatching { Class.forName(it, false, javaClass.classLoader) }.isSuccess }
		assertThat(loadable).isEmpty()
		assertThat(javaClass.getResource("/cz/vutbr/fit/interlockSim/dispatcher/action_batch_schema.json") == null)
			.isTrue()
	}
}
