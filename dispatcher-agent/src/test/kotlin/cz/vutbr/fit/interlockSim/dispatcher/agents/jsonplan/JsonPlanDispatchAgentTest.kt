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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageRenderer
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SingleAttemptDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.InferenceFailureClassifier
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerTickListener
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.TimeoutNoOpCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.adapter
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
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
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The JSON-plan mode against a [MockWebServer] (Issue #1632; converted by name from the retired
 * `ConstrainedJsonEmissionStrategyTest`): one `/api/chat` request per cycle with `format` and `options.seed` and no
 * `tools`; the answer's actions run through the surface's tools in order, an emergency cancel first; their results
 * come in the next cycle message; an unparseable, unknown or cut answer acts on nothing and names its cause.
 */
class JsonPlanDispatchAgentTest {
	private lateinit var server: MockWebServer

	/** The tool calls the agent made, in order: the tool name and its arguments. */
	private val calls = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()

	private val observation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	/** The V2 tools, each recording its call; `set_route` of train `T9` is refused. */
	private val tools: List<DomainTool> =
		ToolGroupRegistry()
			.assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())
			.map { tool ->
				object : DomainTool by tool {
					override suspend fun execute(args: Map<String, Any?>): ToolResult {
						calls += tool.name to args
						return if (args["train"] == "T9") ToolResult.Error("T9 is unknown") else ToolResult.Success("accepted")
					}
				}
			}

	@BeforeEach
	fun setUp() {
		server = MockWebServer()
		server.start()
	}

	@AfterEach
	fun tearDown() {
		server.shutdown()
	}

	private fun agent(config: OllamaExecutorConfig = config()): JsonPlanDispatchAgent =
		JsonPlanDispatchAgent(
			config = config,
			tools = tools,
			systemPrompt = "SYSTEM",
			renderer = CycleMessageRenderer(closingLine = "CLOSE"),
			seed = SEED,
			maxActions = 3
		)

	private fun config(): OllamaExecutorConfig =
		OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/'), modelName = "m:1")

	private fun answer(
		content: String,
		doneReason: String = "stop"
	) {
		val reply =
			"""{"model":"m:1","message":{"role":"assistant","content":${JsonPrimitive(content)},"thinking":"hmm"},""" +
				""""done":true,"done_reason":"$doneReason","prompt_eval_count":900,"eval_count":40}"""
		server.enqueue(MockResponse().setResponseCode(200).setBody(reply).setHeader("Content-Type", "application/json"))
	}

	private fun requestBody(): JsonObject = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

	private fun decide(
		agent: JsonPlanDispatchAgent,
		replies: OllamaCycleReplies = OllamaCycleReplies()
	) = runBlocking { withContext(replies) { agent.decideAsync(observation) } }

	@Test
	fun `one request per cycle carries format and the seed in options, never tools`() {
		answer("""{"actions":[]}""")

		decide(agent())

		assertThat(server.requestCount).isEqualTo(1)
		val body = requestBody()
		assertThat(body.containsKey("tools"), name = "tools").isFalse()
		assertThat(body["format"], name = "format").isEqualTo(JsonPlanSchema.of(tools, 3))
		assertThat(body["options"]!!.jsonObject["seed"]!!.jsonPrimitive.long).isEqualTo(SEED)
		assertThat(body["stream"]!!.jsonPrimitive.content).isEqualTo("false")
		assertThat(body.containsKey("think"), name = "think without a profile value").isFalse()
		val messages = body["messages"]!!.jsonArray.map { it.jsonObject }
		assertThat(messages.map { it["role"]!!.jsonPrimitive.content }).isEqualTo(listOf("system", "user"))
		assertThat(messages.last()["content"]!!.jsonPrimitive.content).contains("CLOSE")
	}

	@Test
	fun `the profile's think flag reaches the request`() {
		answer("""{"actions":[]}""")

		decide(agent(config().copy(think = true)))

		assertThat(requestBody()["think"]!!.jsonPrimitive.content).isEqualTo("true")
	}

	@Test
	fun `a three-action answer runs the three tools in order and returns no decision`() {
		answer(
			"""{"reason":"go","actions":[{"action":"set_route","train":"T1","target":"S5"},""" +
				"""{"action":"renew_route","route":"R2"},{"action":"set_route","train":"T9","target":"S7"}]}"""
		)

		val decisions = decide(agent())

		assertThat(decisions).isEmpty()
		assertThat(calls.toList()).isEqualTo(
			listOf(
				"set_route" to mapOf("train" to "T1", "target" to "S5"),
				"renew_route" to mapOf("route" to "R2"),
				"set_route" to mapOf("train" to "T9", "target" to "S7")
			)
		)
	}

	@Test
	fun `the results of an answer appear in the next cycle message`() {
		answer(
			"""{"actions":[{"action":"set_route","train":"T1","target":"S5"},""" +
				"""{"action":"set_route","train":"T9","target":"S7"}]}"""
		)
		answer("""{"actions":[]}""")
		val agent = agent()

		decide(agent)
		decide(agent)

		requestBody()
		val second =
			requestBody()["messages"]!!
				.jsonArray
				.last()
				.jsonObject["content"]!!
				.jsonPrimitive.content
		assertThat(second).contains(JsonPlanDispatchAgent.RESULTS_HEADER)
		assertThat(second).contains("- set_route(T1, S5): accepted")
		assertThat(second).contains("- set_route(T9, S7): T9 is unknown")
	}

	@ParameterizedTest
	@ValueSource(strings = ["transport", "parse", "cut"])
	fun `a failed cycle keeps the previous answer's results for the next message`(failure: String) {
		answer("""{"actions":[{"action":"set_route","train":"T1","target":"S5"}]}""")
		when (failure) {
			"transport" -> server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
			"parse" -> answer("""{"actions":[""")
			else -> answer("""{"actions":[{"action":"renew_route","route":"R2"}]}""", doneReason = "length")
		}
		answer("""{"actions":[]}""")
		val agent = agent()

		decide(agent)
		val _ = runCatching { decide(agent) }
		decide(agent)

		requestBody()
		requestBody()
		val third =
			requestBody()["messages"]!!
				.jsonArray
				.last()
				.jsonObject["content"]!!
				.jsonPrimitive.content
		assertThat(third).contains(JsonPlanDispatchAgent.RESULTS_HEADER)
		assertThat(third).contains("- set_route(T1, S5): accepted")
	}

	@Test
	fun `an emergency cancel runs before the other actions of the answer`() {
		answer(
			"""{"actions":[{"action":"renew_route","route":"R2"},""" +
				"""{"action":"cancel_route","route":"R4","emergency":true},{"action":"cancel_route","route":"R5"}]}"""
		)

		decide(agent())

		assertThat(calls.map { it.first to it.second["route"] }).isEqualTo(
			listOf("cancel_route" to "R4", "renew_route" to "R2", "cancel_route" to "R5")
		)
		assertThat(calls.first().second["emergency"]).isEqualTo(true)
	}

	@Test
	fun `an unparseable answer acts on nothing and is a PARSE_ERROR`() {
		answer("""{"actions":[{"action":"set_route","train":"T1"""")
		val replies = OllamaCycleReplies()

		val failure = assertFailure { decide(agent(), replies) }

		failure.given { assertThat(InferenceFailureClassifier.classify(it, replies)).isEqualTo(SilentCycleCause.PARSE_ERROR) }
		assertThat(calls.toList()).isEmpty()
	}

	@Test
	fun `an answer with an unknown action acts on none of its actions and is a PARSE_ERROR`() {
		answer(
			"""{"actions":[{"action":"set_route","train":"T1","target":"S5"},{"action":"fly","train":"T1"}]}"""
		)
		val replies = OllamaCycleReplies()

		val failure = assertFailure { decide(agent(), replies) }

		failure.given { assertThat(InferenceFailureClassifier.classify(it, replies)).isEqualTo(SilentCycleCause.PARSE_ERROR) }
		assertThat(calls.toList()).isEmpty()
	}

	@Test
	fun `an answer without its required argument acts on nothing and is a PARSE_ERROR`() {
		answer("""{"actions":[{"action":"set_route","train":"T1"}]}""")
		val replies = OllamaCycleReplies()

		val failure = assertFailure { decide(agent(), replies) }

		failure.given { assertThat(InferenceFailureClassifier.classify(it, replies)).isEqualTo(SilentCycleCause.PARSE_ERROR) }
		assertThat(calls.toList()).isEmpty()
	}

	@Test
	fun `the adapter does not retry a failed JSON-plan cycle - one request, PARSE_ERROR, nothing acts`() {
		answer("""{"actions":[{"action":"set_route","train":"T1"""")
		answer("""{"actions":[{"action":"set_route","train":"T1","target":"S5"}]}""")
		val recorded = CopyOnWriteArrayList<TickRecord>()
		val planAdapter = adapter(agent())
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val decisions = runBlocking { planAdapter.plan(observation) }

		assertThat(decisions).isEmpty()
		assertThat(server.requestCount, name = "requests").isEqualTo(1)
		assertThat(calls.toList()).isEmpty()
		val tick = recorded.single()
		assertThat(tick.outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(tick.timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.EMPTY_UNPARSEABLE)
	}

	@Test
	fun `the JSON-plan agent declines the adapter's retry, a tool-calling agent keeps it`() {
		val jsonPlan: KoogDispatchAgent = agent()
		val toolCalling: KoogDispatchAgent = KoogDispatchAgent { emptyList() }

		assertThat(jsonPlan is SingleAttemptDispatchAgent, name = "JSON-plan agent").isTrue()
		assertThat(toolCalling is SingleAttemptDispatchAgent, name = "tool-calling agent").isFalse()
	}

	@Test
	fun `an empty action list acts on nothing and does not fail`() {
		answer("""{"reason":"nothing to do","actions":[]}""")

		assertThat(decide(agent())).isEmpty()
		assertThat(calls.toList()).isEmpty()
	}

	@Test
	fun `a reply cut by num_predict acts on nothing and is recorded as a cut`() {
		answer("""{"actions":[{"action":"renew_route","route":"R2"}]}""", doneReason = "length")
		val replies = OllamaCycleReplies()

		decide(agent(), replies)

		assertThat(replies.generationCut).isTrue()
		assertThat(calls.toList()).isEmpty()
	}

	@Test
	fun `the reply's facts are recorded for the cycle`() {
		answer("""{"actions":[]}""")
		val replies = OllamaCycleReplies()

		decide(agent(), replies)

		val facts = replies.replyFacts.single()
		assertThat(facts.evalCount).isEqualTo(40)
		assertThat(facts.promptEvalCount).isEqualTo(900)
		assertThat(facts.thinkingChars).isEqualTo(3)
		assertThat(facts.doneReason).isEqualTo("stop")
	}

	@Test
	fun `an HTTP error is a TRANSPORT failure`() {
		server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
		val replies = OllamaCycleReplies()

		val failure = assertFailure { decide(agent(), replies) }

		failure.given { assertThat(InferenceFailureClassifier.classify(it, replies)).isEqualTo(SilentCycleCause.TRANSPORT) }
		assertThat(replies.replyFacts.firstOrNull()).isNull()
	}

	@ParameterizedTest
	@ValueSource(strings = ["{}", "{\"message\":null}", "{\"error\":\"model not found\"}"])
	fun `an HTTP 200 body without a message is a TRANSPORT failure and no model reply`(body: String) {
		server.enqueue(MockResponse().setResponseCode(200).setBody(body).setHeader("Content-Type", "application/json"))
		val replies = OllamaCycleReplies()

		val failure = assertFailure { decide(agent(), replies) }

		failure.given { assertThat(InferenceFailureClassifier.classify(it, replies)).isEqualTo(SilentCycleCause.TRANSPORT) }
		assertThat(replies.replyFacts.firstOrNull()).isNull()
		assertThat(calls.toList()).isEmpty()
	}

	private companion object {
		const val SEED = 4242L
	}
}
