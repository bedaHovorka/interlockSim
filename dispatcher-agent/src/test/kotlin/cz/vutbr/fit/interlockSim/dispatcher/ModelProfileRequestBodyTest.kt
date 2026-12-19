/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.tools.ToolRegistry
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.dispatcher.agents.DefaultAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.agents.V2SystemPrompt
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelFactory
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * The wired proof of the model profile (Issue #1587), in CI with no Ollama: the `/api/chat` request body of the real
 * [DefaultAgentService] → [OllamaSimpleExecutor] stack, built from a shipped profile, carries the derived tag as
 * `model`, the profile's `temperature` and `num_ctx`, an explicit `think` for ThinkingCap and no `think` key for the
 * default profile, whose body equals the body the dispatcher sent before #1587.
 */
@DisplayName("The model profile reaches the request body (Issue #1587)")
class ModelProfileRequestBodyTest {
	private lateinit var server: MockWebServer
	private val chatBodies = ConcurrentLinkedQueue<String>()

	private val observation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	@BeforeEach
	fun setUp() {
		server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse {
					if (request.path == "/api/chat") chatBodies += request.body.readUtf8()
					val body =
						"""{"model":"m","message":{"role":"assistant","content":"Nothing to do."},""" +
							""""done":true,"done_reason":"stop","prompt_eval_count":9,"eval_count":3}"""
					return MockResponse().setResponseCode(200).setBody(body).setHeader("Content-Type", "application/json")
				}
			}
		server.start()
	}

	@AfterEach
	fun tearDown() {
		server.shutdown()
	}

	private fun endpointConfig(): OllamaExecutorConfig =
		OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/'))

	/** The body of one cycle of the dispatcher agent built from [config]. */
	private fun requestBodyOf(config: OllamaExecutorConfig): JsonObject {
		chatBodies.clear()
		val executor = OllamaSimpleExecutor(config)
		try {
			runBlocking {
				DefaultAgentService(executor, config)
					.createDispatchAgent(modelName = config.modelName, tools = emptyList(), systemPrompt = SYSTEM_PROMPT)
					.decideAsync(observation)
			}
		} finally {
			executor.close()
		}
		return Json.parseToJsonElement(checkNotNull(chatBodies.peek()) { "no /api/chat request" }).jsonObject
	}

	@Test
	fun `ThinkingCap sends its derived tag, temperature 1, num_ctx and an explicit think`() {
		val profile = checkNotNull(DispatcherModelProfiles.shipped.byId(THINKING_CAP))
		val body = requestBodyOf(endpointConfig().forProfile(profile))

		assertThat(body.getValue("model").jsonPrimitive.content).isEqualTo("thinkingcap-qwen-dispatcher:latest")
		val options = body.getValue("options").jsonObject
		assertThat(options.getValue("temperature").jsonPrimitive.double).isEqualTo(1.0)
		assertThat(options.getValue("num_ctx").jsonPrimitive.long).isEqualTo(16_384L)
		assertThat(body["think"]?.jsonPrimitive?.boolean).isNotNull().isEqualTo(true)
		// Issue #1639: the variant Order 10 runs; its system prompt is the V2 one.
		assertThat(profile.promptVariant).isEqualTo(PromptVariant.V2)
		assertThat(KoogAgentFactory.buildSystemPrompt(profile.maxActionsPerTick, profile.promptVariant, 2))
			.isEqualTo(V2SystemPrompt.build(profile.maxActionsPerTick, 2))
	}

	@Test
	fun `the default profile sends no think key and the body the dispatcher sent before the profile`() {
		val profile = checkNotNull(DispatcherModelProfiles.shipped.byId(DEFAULT_PROFILE))
		val body = requestBodyOf(endpointConfig().forProfile(profile))

		assertThat(body.getValue("model").jsonPrimitive.content).isEqualTo("qwen2.5:7b-instruct")
		val options = body.getValue("options").jsonObject
		assertThat(options.getValue("temperature").jsonPrimitive.double).isEqualTo(0.28f.toDouble())
		assertThat(options.getValue("num_ctx").jsonPrimitive.long).isEqualTo(16_384L)
		assertThat(body.containsKey("think"), name = "think key").isFalse()
		// The user message differs by construction (the dispatcher renders its own observation); all else is equal.
		val before = requestBodyBeforeTheProfile()
		assertThat(JsonObject(body - "messages")).isEqualTo(JsonObject(before - "messages"))
		assertThat(body.getValue("messages").jsonArray.first()).isEqualTo(before.getValue("messages").jsonArray.first())
	}

	@Test
	fun `a profile for an unknown model tag runs a scripted cycle with no code change`() {
		// Issue #1633: a new model needs a profile, never a code change (no model-name list, no code default).
		val fixture =
			"""
			acme-dispatch.tag=acme-dispatch:3b-test
			acme-dispatch.derivedTag=acme-dispatch:3b-test
			acme-dispatch.numCtx=32768
			acme-dispatch.temperature=0.5
			acme-dispatch.toolMode=INLINED_TOOL_CALLS
			acme-dispatch.promptVariant=REVISED
			acme-dispatch.inferenceTimeoutSeconds=45
			acme-dispatch.maxAgentIterations=12
			""".trimIndent()
		val profiles = DispatcherModelProfiles.load(fixture.byteInputStream())
		val profile = profiles.resolve(defaultModel = "acme-dispatch:3b-test", properties = { null })

		val body = requestBodyOf(endpointConfig().forProfile(profile))

		assertThat(body.getValue("model").jsonPrimitive.content).isEqualTo("acme-dispatch:3b-test")
		val options = body.getValue("options").jsonObject
		assertThat(options.getValue("temperature").jsonPrimitive.double).isEqualTo(0.5)
		assertThat(options.getValue("num_ctx").jsonPrimitive.long).isEqualTo(32_768L)
		assertThat(body.containsKey("think"), name = "think key").isFalse()
	}

	/** The body of the agent built the way `DefaultAgentService` built it before #1587 (Koog's `llmModel` overload). */
	private fun requestBodyBeforeTheProfile(): JsonObject {
		chatBodies.clear()
		val config = endpointConfig()
		val executor = OllamaSimpleExecutor(config)
		try {
			runBlocking {
				AIAgent(
					promptExecutor = executor.getExecutor(),
					llmModel = OllamaModelFactory.toolCapableModel(config.modelName, config.contextWindowTokens),
					toolRegistry = ToolRegistry { },
					systemPrompt = SYSTEM_PROMPT,
					temperature = config.temperature.toDouble(),
					maxIterations = config.maxAgentIterations
				).run(USER_MESSAGE)
			}
		} catch (_: Exception) {
			// Only the request matters; the reply handling of the bare agent is not under test.
		} finally {
			executor.close()
		}
		return Json.parseToJsonElement(checkNotNull(chatBodies.peek()) { "no /api/chat request" }).jsonObject
	}

	private companion object {
		const val DEFAULT_PROFILE = "qwen25-7b-instruct"
		const val THINKING_CAP = "thinkingcap-qwen-dispatcher"
		const val SYSTEM_PROMPT = "You are a test dispatcher."
		const val USER_MESSAGE = "observation"
	}
}
