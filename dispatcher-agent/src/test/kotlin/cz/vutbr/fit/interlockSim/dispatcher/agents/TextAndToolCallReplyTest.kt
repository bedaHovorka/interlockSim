/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.executor.ToolCallTextRemovingPromptExecutor
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * What the agent of [DefaultAgentService] does with a reply that holds text and tool calls (Issue #1830), against a
 * [MockWebServer] that answers `/api/chat` with scripted bodies; no live Ollama is called. On [ToolSurface.V2] the
 * calls run, in both tool-calling modes; on [ToolSurface.V1] the behaviour is pinned as it was. Why Koog alone drops
 * them: [ToolCallTextRemovingPromptExecutor].
 */
class TextAndToolCallReplyTest {
	private lateinit var server: MockWebServer
	private val scripted = ConcurrentLinkedQueue<String>()
	private val requests = CopyOnWriteArrayList<JsonObject>()
	private val executed = CopyOnWriteArrayList<String>()

	@BeforeEach
	fun startServer() {
		server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse {
					val response = MockResponse().setHeader("Content-Type", "application/json")
					if (request.path != "/api/chat") return response.setBody("{}")
					requests += Json.parseToJsonElement(request.body.readUtf8()).jsonObject
					// An unscripted request is a failure of the test, not an endless loop.
					return scripted.poll()?.let(response::setBody) ?: response.setResponseCode(500)
				}
			}
		server.start()
	}

	@AfterEach
	fun stopServer() {
		server.shutdown()
	}

	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `V2 runs the calls of a reply to a tool result that also holds text, in their order`(toolMode: ToolMode) {
		script(
			reply(calls = listOf("S1")),
			reply(content = TEXT, thinking = THINKING, calls = listOf("S2", "S3")),
			reply(content = "Done.")
		)

		runCycle(ToolSurface.V2, toolMode)

		assertThat(executed).containsExactly("S1", "S2", "S3")
		assertThat(requests.size, name = "requests").isEqualTo(3)
	}

	@Test
	fun `V2 runs the call of a reply to a tool result whose text is blank`() {
		script(reply(calls = listOf("S1")), reply(content = "\n\n", calls = listOf("S2")), reply(content = "Done."))

		runCycle(ToolSurface.V2)

		assertThat(executed).containsExactly("S1", "S2")
	}

	@Test
	fun `the next V2 request carries the calls of the reply without its text`() {
		script(reply(calls = listOf("S1")), reply(content = TEXT, calls = listOf("S2")), reply(content = "Done."))

		runCycle(ToolSurface.V2)

		val sent = assistantMessages(requests.last()).last()
		assertThat(sent.text("content")).isEqualTo("")
		assertThat(sent.getValue("tool_calls").jsonArray.size, name = "calls").isEqualTo(1)
	}

	@Test
	fun `a V2 reply with text only ends the cycle`() {
		script(reply(calls = listOf("S1")), reply(content = TEXT))

		runCycle(ToolSurface.V2)

		assertThat(executed).containsExactly("S1")
		assertThat(requests.size, name = "requests").isEqualTo(2)
	}

	@Test
	fun `a first V2 reply with text only ends the cycle without a call`() {
		script(reply(content = TEXT))

		runCycle(ToolSurface.V2)

		assertThat(executed).isEmpty()
		assertThat(requests.size, name = "requests").isEqualTo(1)
	}

	@Test
	fun `the text of a first V2 reply beside a call is not sent back`() {
		script(reply(content = TEXT, calls = listOf("S1")), reply(content = "Done."))

		runCycle(ToolSurface.V2)

		assertThat(executed).containsExactly("S1")
		assertThat(requests.size, name = "requests").isEqualTo(2)
		assertThat(
			assistantMessages(requests.last()).single().text("content"),
			name = "the next request carries the first reply without its text"
		).isEqualTo("")
	}

	@Test
	fun `the observer and the capture see the V2 reply as Ollama sent it`(
		@TempDir dir: Path
	) {
		script(reply(calls = listOf("S1")), reply(content = TEXT, calls = listOf("S2")), reply(content = "Done."))
		val replies = OllamaCycleReplies()
		val run = PromptCapture(dir).beginRun()
		val capture = run.beginCycle()

		runBlocking { withContext(replies + capture) { cycle(ToolSurface.V2, ToolMode.INLINED_TOOL_CALLS) } }
		capture.finish(null)

		assertThat(replies.replyFacts.map { it.contentChars }).containsExactly(0, TEXT.length, "Done.".length)
		assertThat(Files.readString(run.dir.resolve("reply-0001.json"))).contains(TEXT)
	}

	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `V1 still ends the cycle at the text of a reply to a tool result`(toolMode: ToolMode) {
		script(reply(calls = listOf("S1")), reply(content = TEXT, calls = listOf("S2")))

		runCycle(ToolSurface.V1, toolMode)

		assertThat(executed).containsExactly("S1")
		assertThat(requests.size, name = "requests").isEqualTo(2)
	}

	@Test
	fun `V1 still sends the text of a first reply back beside its calls`() {
		script(reply(content = TEXT, calls = listOf("S1")), reply(content = "Done."))

		runCycle(ToolSurface.V1)

		assertThat(executed).containsExactly("S1")
		assertThat(assistantMessages(requests.last()).single().text("content")).isEqualTo(TEXT)
	}

	private fun script(vararg bodies: String) {
		scripted += bodies
	}

	/** An `/api/chat` body with one `set_route` call per target of [calls]. */
	private fun reply(
		content: String = "",
		thinking: String? = null,
		calls: List<String> = emptyList()
	): String {
		val toolCalls =
			calls.joinToString(",") {
				"""{"function":{"name":"set_route","arguments":{"train":"T1","target":"$it"}}}"""
			}
		val fields =
			listOfNotNull(
				""""role":"assistant"""",
				""""content":${JsonPrimitive(content)}""",
				thinking?.let { """"thinking":${JsonPrimitive(it)}""" },
				if (calls.isEmpty()) null else """"tool_calls":[$toolCalls]"""
			)
		return """{"model":"m","message":{${fields.joinToString(",")}},"done":true,"done_reason":"stop",""" +
			""""prompt_eval_count":900,"eval_count":5}"""
	}

	private fun assistantMessages(request: JsonObject): List<JsonObject> =
		request
			.getValue("messages")
			.jsonArray
			.map { it.jsonObject }
			.filter { it.text("role") == "assistant" }

	private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.content

	private fun runCycle(
		surface: ToolSurface,
		toolMode: ToolMode = ToolMode.INLINED_TOOL_CALLS
	) = runBlocking { cycle(surface, toolMode) }

	/** One dispatch cycle of an agent on [surface] in [toolMode], built by the real service and executor. */
	private suspend fun cycle(
		surface: ToolSurface,
		toolMode: ToolMode
	) {
		val config =
			OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/'), toolMode = toolMode)
		val executor = OllamaSimpleExecutor(config)
		try {
			DefaultAgentService(executor, config)
				.createDispatchAgent(
					modelName = config.modelName,
					tools = listOf(setRouteDouble()),
					systemPrompt = "You are a test dispatcher.",
					messageParts = CycleMessageParts(PromptBudget(surface))
				).decideAsync(
					DispatchObservation(
						snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
						unapprovedTrains = emptyList(),
						innerBlockInputs = emptyList(),
						outerBlockInputs = emptyList()
					)
				)
		} finally {
			executor.close()
		}
	}

	/** Records the target of every executed call. */
	private fun setRouteDouble() =
		object : DomainTool {
			override val name = "set_route"
			override val description = "Sets a route (test double)."
			override val parameters =
				listOf("train", "target").map { DomainToolParameter(it, "The $it.", DomainToolParameterType.String) }

			override suspend fun execute(args: Map<String, Any?>): ToolResult {
				executed += args.getValue("target").toString()
				return ToolResult.Success("route set")
			}
		}

	private companion object {
		const val TEXT = "The first route is refused, so I set the other one."
		const val THINKING = "S2 is free."
	}
}
