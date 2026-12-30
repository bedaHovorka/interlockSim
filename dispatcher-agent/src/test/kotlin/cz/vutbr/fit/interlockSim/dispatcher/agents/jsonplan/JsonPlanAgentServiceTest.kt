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

import assertk.assertFailure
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
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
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

	private val v2Tools =
		ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())

	@Test
	fun `the answer text names every schema tool with its arguments, one source with the schema (ruling 4a)`() {
		val text = JsonPlanAgentService.answerText(3, v2Tools)
		val toolLines = text.lines().filter { it.startsWith("- ") }

		v2Tools.forEach { tool ->
			val line = toolLines.single { it.startsWith("- ${tool.name}(") }
			assertThat(line, name = tool.name).contains(tool.description)
			tool.parameters.forEach { parameter ->
				val marked = if (parameter.required) parameter.name else "${parameter.name}?"
				assertThat(line, name = "${tool.name} ${parameter.name}").contains(marked)
				assertThat(line, name = "${tool.name} ${parameter.name} meaning").contains(parameter.description)
			}
		}
		assertThat(toolLines.size).isEqualTo(v2Tools.size)
	}

	@Test
	fun `the answer text maps the surface prompt's plain-text sentence and no_op step onto the answer (ruling 4b)`() {
		val text = JsonPlanAgentService.answerText(3, v2Tools)

		assertThat(text).contains("the short plain-text sentence the steps above ask for is your reason")
		assertThat(text).contains("call no_op once means an actions list of just no_op, or an empty actions list")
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
			assertThat(messages.first()).contains(JsonPlanAgentService.answerText(3, tools))
			assertThat(messages.last().trimEnd()).endsWith(JsonPlanAgentService.CLOSING_LINE)
		} finally {
			server.shutdown()
		}
	}

	/** Issue #1804: the profile refuses the combination; a caller that goes around it fails here, not silently. */
	@Test
	fun `the JSON-plan service refuses a cycle message that asks for real tool calls`() {
		val parts = CycleMessageParts(PromptBudget(ToolSurface.V2), asksForRealToolCalls = true)

		assertFailure {
			runBlocking {
				JsonPlanAgentService(OllamaExecutorConfig(), seed = 5L, maxActions = 3).createDispatchAgent(
					modelName = "derived:1",
					tools = v2Tools,
					systemPrompt = null,
					cycleHistory = CycleHistory(capacity = 0),
					outcomeFeed = null,
					stationCapacity = 4,
					messageParts = parts
				)
			}
		}.isInstanceOf(IllegalArgumentException::class)
	}
}
