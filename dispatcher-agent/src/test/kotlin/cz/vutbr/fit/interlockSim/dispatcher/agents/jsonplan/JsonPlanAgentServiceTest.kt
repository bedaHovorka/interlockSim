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
import assertk.assertions.contains
import assertk.assertions.endsWith
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isSameInstanceAs
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.AgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageParts
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptBudget
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Test

/** The profile's tool mode selects the agent service (Issue #1632), and the JSON-plan service builds its agent. */
class JsonPlanAgentServiceTest {
	private val defaultProfile = checkNotNull(DispatcherModelProfiles.shipped.byTag("qwen2.5:7b-instruct"))
	private val jsonPlanProfile = defaultProfile.copy(promptVariant = PromptVariant.V2, toolMode = ToolMode.JSON_PLAN)

	@Test
	fun `the tool-calling mode keeps the shared tool-calling service`() {
		val shared = mockk<AgentService>()

		assertThat(agentServiceFor(defaultProfile, OllamaExecutorConfig(), seed = 5L) { shared }).isSameInstanceAs(shared)
	}

	@Test
	fun `the JSON-plan mode gets a JSON-plan service with the run's seed`() {
		val service = agentServiceFor(jsonPlanProfile, OllamaExecutorConfig(), seed = 5L) { error("not the shared one") }

		assertThat(service).isInstanceOf(JsonPlanAgentService::class)
		assertThat((service as JsonPlanAgentService).seed).isEqualTo(5L)
	}

	@Test
	fun `the JSON-plan agent sends the answer format in the system prompt and its closing line last`() {
		val server = MockWebServer()
		server.enqueue(
			MockResponse()
				.setResponseCode(200)
				.setBody("""{"message":{"role":"assistant","content":"{\"actions\":[]}"},"done":true,"done_reason":"stop"}""")
		)
		server.start()
		try {
			val config = OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/'))
			val tools =
				ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())
			val agent =
				runBlocking {
					JsonPlanAgentService(config, seed = 5L, maxActions = 3).createDispatchAgent(
						modelName = "derived:1",
						tools = tools,
						systemPrompt = "SURFACE PROMPT",
						messageParts = CycleMessageParts(PromptBudget(ToolSurface.V2))
					)
				}

			runBlocking {
				agent.decideAsync(
					DispatchObservation(SimulationSnapshot.EMPTY.copy(simTime = 1.0), emptyList(), emptyList(), emptyList())
				)
			}

			val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
			val messages = body["messages"]!!.jsonArray.map { it.jsonObject["content"]!!.jsonPrimitive.content }
			assertThat(body["model"]!!.jsonPrimitive.content).isEqualTo("derived:1")
			assertThat(messages.first()).startsWith("SURFACE PROMPT")
			assertThat(messages.first()).contains(JsonPlanAgentService.answerText(3))
			assertThat(messages.last().trimEnd()).endsWith(JsonPlanAgentService.CLOSING_LINE)
		} finally {
			server.shutdown()
		}
	}
}
