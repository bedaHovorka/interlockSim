/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.executor

import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Instant
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * The tool mode on the wire (Issue #1638, SP11.7), in CI with no Ollama: the `/api/chat` body [OllamaSimpleExecutor]
 * sends for a turn that carries a tool result. [ToolMode.NATIVE_TOOL_RESULTS] sends the result as an Ollama
 * `role=tool` message whose content names the tool and its outcome, one message per result in part order; the default
 * profile selects the inlined transport and sends a pinned body.
 */
@DisplayName("The tool mode reaches the request body (Issue #1638)")
class ToolModeRequestBodyTest {
	private lateinit var server: MockWebServer
	private val chatBodies = ConcurrentLinkedQueue<String>()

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

	private fun endpoint(): String = server.url("/").toString().trimEnd('/')

	private fun configOf(profileId: String): OllamaExecutorConfig =
		OllamaExecutorConfig(ollamaEndpoint = endpoint())
			.forProfile(checkNotNull(DispatcherModelProfiles.shipped.byId(profileId)))

	/** A cycle's second turn: the observation, the model's tool call, and the rejected result of that call. */
	private val exchange: Prompt =
		Prompt(
			messages =
				listOf(
					Message.System(content = "You are a test dispatcher.", metaInfo = RequestMetaInfo.Empty),
					Message.User(content = "Dispatch cycle at simTime=10.0", metaInfo = RequestMetaInfo.Empty),
					Message.Assistant(
						parts =
							listOf(
								MessagePart.Tool.Call(
									id = "call-1",
									tool = "set_route",
									args = """{"from":"k1","to":"S2"}"""
								)
							),
						metaInfo = ResponseMetaInfo(Instant.DISTANT_PAST)
					),
					Message.User(
						parts =
							listOf(
								MessagePart.Tool.Result(
									id = "call-1",
									tool = "set_route",
									output = "Unknown fromEndpointName 'k1'",
									isError = true
								)
							),
						metaInfo = RequestMetaInfo.Empty
					)
				),
			id = "tool-mode"
		)

	/** A turn after a reply of two calls: a refused `set_route` and an accepted `approve_train`, in that order. */
	private val twoResults: Prompt =
		Prompt(
			messages =
				listOf(
					Message.User(content = "Dispatch cycle at simTime=10.0", metaInfo = RequestMetaInfo.Empty),
					Message.Assistant(
						parts =
							listOf(
								MessagePart.Tool.Call(id = "call-1", tool = "set_route", args = """{"train":"T9"}"""),
								MessagePart.Tool.Call(id = "call-2", tool = "approve_train", args = """{"trainId":"T1"}""")
							),
						metaInfo = ResponseMetaInfo(Instant.DISTANT_PAST)
					),
					Message.User(
						parts =
							listOf(
								MessagePart.Tool.Result(id = "call-1", tool = "set_route", output = "REFUSED", isError = true),
								MessagePart.Tool.Result(id = "call-2", tool = "approve_train", output = "emitted")
							),
						metaInfo = RequestMetaInfo.Empty
					)
				),
			id = "tool-mode-two"
		)

	/** The raw body [executor] sends for [prompt] with the model of [config]. */
	private fun bodyOf(
		executor: PromptExecutor,
		config: OllamaExecutorConfig,
		prompt: Prompt = exchange
	): String {
		chatBodies.clear()
		executor.use {
			runBlocking {
				it.execute(prompt, OllamaModelFactory.toolCapableModel(config.modelName, config.contextWindowTokens))
			}
		}
		return checkNotNull(chatBodies.peek()) { "no /api/chat request" }
	}

	private fun messagesOf(body: String): List<JsonObject> =
		Json
			.parseToJsonElement(body)
			.jsonObject
			.getValue("messages")
			.jsonArray
			.map { it.jsonObject }

	@Test
	fun `the native mode sends the tool result as role tool, with the tool name and the outcome in its content`() {
		val config = configOf(DEFAULT_PROFILE).copy(toolMode = ToolMode.NATIVE_TOOL_RESULTS)
		val messages = messagesOf(bodyOf(OllamaSimpleExecutor(config).getExecutor(), config))

		// Koog 1.1.1 emits a user message for every Message.User, so a tool-result-only turn keeps its empty user turn.
		assertThat(messages.map { it.getValue("role").jsonPrimitive.content })
			.containsExactly("system", "user", "assistant", "user", "tool")
		assertThat(
			messages
				.last()
				.getValue("content")
				.jsonPrimitive.content
		).isEqualTo("Tool set_route returned an error: Unknown fromEndpointName 'k1'")
	}

	@Test
	fun `the native mode sends the results of two calls as two tool messages in the order of the parts`() {
		val config = configOf(DEFAULT_PROFILE).copy(toolMode = ToolMode.NATIVE_TOOL_RESULTS)
		val messages = messagesOf(bodyOf(OllamaSimpleExecutor(config).getExecutor(), config, twoResults))

		assertThat(messages.map { it.getValue("role").jsonPrimitive.content })
			.containsExactly("user", "assistant", "user", "tool", "tool")
		assertThat(messages.takeLast(2).map { it.getValue("content").jsonPrimitive.content }).containsExactly(
			"Tool set_route returned an error: REFUSED",
			"Tool approve_train returned: emitted"
		)
	}

	@Test
	fun `the inlined mode sends the same text as the content of a user message`() {
		val config = configOf(DEFAULT_PROFILE)
		val messages = messagesOf(bodyOf(OllamaSimpleExecutor(config).getExecutor(), config))

		assertThat(messages.map { it.getValue("role").jsonPrimitive.content })
			.containsExactly("system", "user", "assistant", "user")
		assertThat(
			messages
				.last()
				.getValue("content")
				.jsonPrimitive.content
		).isEqualTo("Tool set_route returned an error: Unknown fromEndpointName 'k1'")
	}

	@Test
	fun `the default profile selects the inlined transport and sends the pinned request body`() {
		val config = configOf(DEFAULT_PROFILE)
		assertThat(config.toolMode).isEqualTo(ToolMode.INLINED_TOOL_CALLS)

		val body = bodyOf(OllamaSimpleExecutor(config).getExecutor(), config)

		assertThat(body).isEqualTo(INLINED_BODY)
	}

	private companion object {
		const val DEFAULT_PROFILE = "qwen25-7b-instruct"

		/** The body of [exchange] on the default profile: the tool result inlined as the last user message's text. */
		const val INLINED_BODY =
			"""{"model":"qwen2.5:7b-instruct","messages":[{"role":"system","content":"You are a test dispatcher."},""" +
				"""{"role":"user","content":"Dispatch cycle at simTime=10.0"},{"role":"assistant","content":"",""" +
				""""tool_calls":[{"function":{"name":"set_route","arguments":{"from":"k1","to":"S2"}}}]},""" +
				"""{"role":"user","content":"Tool set_route returned an error: Unknown fromEndpointName 'k1'"}],""" +
				""""options":{"num_ctx":16384},"stream":false}"""
	}
}
