/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.agents.DefaultAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameter
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * Each SP11 silent-cycle cause produced from a scripted Ollama reply (Issue #1635): the real
 * [KoogAgentPlanAdapter] → [DefaultAgentService] → [OllamaSimpleExecutor] stack runs against [MockWebServer], so
 * the exceptions Koog 1.1.1 throws for each wire shape reach `InferenceFailureClassifier` as in production. No live
 * Ollama is called.
 */
@DisplayName("Each silent-cycle cause comes from its scripted reply (Issue #1635)")
class SilentCycleCauseScriptedTest {
	private companion object {
		const val MODEL_NAME = "qwen2.5:7b-instruct"
		const val TOOL = "inspect_station"
		const val DEFAULT_ITERATIONS = 20

		fun chat(
			message: String,
			doneReason: String = "stop",
			evalCount: Int = 5
		): String =
			"""{"model":"$MODEL_NAME","message":$message,"done":true,"done_reason":"$doneReason",""" +
				""""prompt_eval_count":900,"eval_count":$evalCount}"""

		/** A finished answer in plain text with no tool call. */
		val TEXT_ANSWER = chat("""{"role":"assistant","content":"Nothing to do."}""")

		/** A thinking model whose `num_predict` cap cut it while thinking. */
		val CUT_REPLY =
			chat(
				"""{"role":"assistant","content":"","thinking":"Let me think about the queued train"}""",
				doneReason = "length",
				evalCount = 2048
			)

		/** A tool call whose arguments are a broken string, not a JSON object. */
		val UNPARSEABLE_CALL =
			chat("""{"role":"assistant","content":"","tool_calls":[{"function":{"name":"$TOOL","arguments":"{bad"}}]}""")

		/** A valid tool call; repeated, it keeps the agent's tool loop running. */
		val TOOL_CALL =
			chat(
				"""{"role":"assistant","content":"","tool_calls":[{"function":{"name":"$TOOL",""" +
					""""arguments":{"trainId":"Train #1"}}}]}"""
			)
	}

	private lateinit var server: MockWebServer
	private val chatRequests = AtomicInteger()

	/** The scripted `/api/chat` responses, served in order; the last one repeats. */
	private val script = ConcurrentLinkedQueue<MockResponse>()

	@Volatile
	private var lastResponse: MockResponse = MockResponse().setBody(TEXT_ANSWER)

	private val observation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
			unapprovedTrains = listOf(QueuedTrainObservation("Train #1", "A", "B")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	private val inspect =
		object : DomainTool {
			override val name = TOOL
			override val description = "Reads the station state (test double)."
			override val parameters =
				listOf(DomainToolParameter("trainId", "The train id.", DomainToolParameterType.String))

			override suspend fun execute(args: Map<String, Any?>): ToolResult = ToolResult.Success("all quiet")
		}

	private fun json(body: String): MockResponse =
		MockResponse().setResponseCode(200).setBody(body).setHeader("Content-Type", "application/json")

	private fun serve(vararg bodies: String) {
		bodies.forEach { script.add(json(it)) }
	}

	@BeforeEach
	fun setUp() {
		server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse {
					if (request.path != "/api/chat") return json("{}")
					chatRequests.incrementAndGet()
					script.poll()?.let { lastResponse = it }
					return lastResponse
				}
			}
		server.start()
	}

	@AfterEach
	fun tearDown() {
		server.shutdown()
	}

	private class Stack(
		val adapter: KoogAgentPlanAdapter,
		val recorder: DefaultDispatcherRunRecorder,
		val ticks: MutableList<TickRecord>
	) {
		fun cycle(observation: DispatchObservation) = runBlocking { adapter.plan(observation) }

		fun causes(): List<SilentCycleCause?> = ticks.map { SilentCycleCause.of(it.outcome, it.timeoutNoOpCause) }
	}

	private fun <T> withStack(
		endpoint: String = server.url("/").toString().trimEnd('/'),
		inferenceTimeout: Duration = Duration.ofSeconds(10),
		maxAgentIterations: Int = DEFAULT_ITERATIONS,
		block: (Stack) -> T
	): T {
		val config = OllamaExecutorConfig(ollamaEndpoint = endpoint, maxAgentIterations = maxAgentIterations)
		val executor = OllamaSimpleExecutor(config)
		var adapter: KoogAgentPlanAdapter? = null
		try {
			val agent =
				runBlocking {
					DefaultAgentService(executor, config).createDispatchAgent(
						modelName = config.modelName,
						tools = listOf(inspect),
						systemPrompt = "You are a test dispatcher."
					)
				}
			val agentFactory = mockk<KoogAgentFactory>()
			coEvery { agentFactory.createAgent(any()) } returns agent
			val planAdapter =
				KoogAgentPlanAdapter(
					agentFactory,
					mockk<DefaultSimulationContext>(),
					inferenceTimeout,
					CorrelationCycleCounter(),
					SinkHolder()
				)
			adapter = planAdapter
			val recorder =
				DefaultDispatcherRunRecorder(
					runId = "silent-causes",
					arm = DispatcherArm.LLM_TOOL_CALLING,
					params =
						RunParameters(
							tickPeriodMs = 0L,
							historyN = 0,
							temperature = 0.0,
							maxActionsPerTick = 3,
							model = MODEL_NAME,
							seed = null
						)
				)
			val ticks = mutableListOf<TickRecord>()
			planAdapter.addTickListener { record ->
				ticks.add(record)
				recorder.onTick(record)
			}
			return block(Stack(planAdapter, recorder, ticks))
		} finally {
			// Release the cached Koog agent before its executor closes; releaseAgent is idempotent.
			adapter?.releaseAgent()
			executor.close()
		}
	}

	@Test
	fun `a length cut is THINKING_TRUNCATED`() {
		serve(CUT_REPLY)
		withStack { stack ->
			assertThat(stack.cycle(observation)).isEmpty()
			assertThat(stack.causes()).containsExactly(SilentCycleCause.THINKING_TRUNCATED)
		}
	}

	@Test
	fun `an answer with no tool call is NO_TOOL_CALL and moves no breaker`() {
		serve(TEXT_ANSWER)
		withStack { stack ->
			stack.cycle(observation)
			assertThat(stack.ticks.map { it.timeoutNoOpCause }).containsExactly(TimeoutNoOpCause.NO_TOOL_CALL)
			assertThat(stack.causes()).containsExactly(SilentCycleCause.NO_TOOL_CALL)
			assertThat(stack.adapter.circuitBreaker.consecutiveFailures).isEqualTo(0)
		}
	}

	@Test
	fun `a reply with neither text nor a tool call is NO_TOOL_CALL`() {
		serve(chat("""{"role":"assistant","content":""}"""))
		withStack { stack ->
			stack.cycle(observation)
			assertThat(stack.causes()).containsExactly(SilentCycleCause.NO_TOOL_CALL)
		}
	}

	@Test
	fun `an unparseable tool call is PARSE_ERROR`() {
		serve(UNPARSEABLE_CALL)
		withStack { stack ->
			stack.cycle(observation)
			assertThat(stack.ticks.map { it.timeoutNoOpCause }).containsExactly(TimeoutNoOpCause.EMPTY_UNPARSEABLE)
			assertThat(stack.causes()).containsExactly(SilentCycleCause.PARSE_ERROR)
		}
	}

	@Test
	fun `Ollama's own refusal to parse a tool call is PARSE_ERROR`() {
		script.add(json("""{"error":"error parsing tool call: raw='{bad'"}""").setResponseCode(500))
		withStack { stack ->
			stack.cycle(observation)
			assertThat(stack.causes()).containsExactly(SilentCycleCause.PARSE_ERROR)
		}
	}

	@Test
	fun `a retry whose tool call fails to parse after an empty first body is PARSE_ERROR`() {
		// The empty body fails the first attempt; the one retry of the same cycle gets a parseable envelope whose
		// tool-call arguments are broken. The cycle's cause comes from the latest reply.
		script.add(json(""))
		serve(UNPARSEABLE_CALL)
		withStack { stack ->
			stack.cycle(observation)
			assertThat(chatRequests.get(), name = "the empty body was retried once").isEqualTo(2)
			assertThat(stack.causes()).containsExactly(SilentCycleCause.PARSE_ERROR)
		}
	}

	@Test
	fun `a tool loop that hits maxAgentIterations is ITERATIONS_EXHAUSTED`() {
		serve(TOOL_CALL)
		withStack(maxAgentIterations = 3) { stack ->
			stack.cycle(observation)
			assertThat(stack.ticks.map { it.timeoutNoOpCause })
				.containsExactly(TimeoutNoOpCause.ITERATIONS_EXHAUSTED)
			assertThat(stack.causes()).containsExactly(SilentCycleCause.ITERATIONS_EXHAUSTED)
		}
	}

	@Test
	fun `three exhausted tool loops in a row keep the breaker closed and the fourth cycle is attempted`() {
		// Issue #1714 (F1 of the #1630 ruling): the server answered every call, so the breaker records a success.
		serve(TOOL_CALL)
		withStack(maxAgentIterations = 3) { stack ->
			repeat(LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD) { stack.cycle(observation) }
			val requestsAfterThree = chatRequests.get()

			stack.cycle(observation)

			val breaker = stack.adapter.circuitBreaker
			assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.CLOSED)
			assertThat(breaker.openCount).isEqualTo(0L)
			assertThat(chatRequests.get(), name = "the fourth cycle called the model").isGreaterThan(requestsAfterThree)
			assertThat(stack.causes()).containsExactly(
				SilentCycleCause.ITERATIONS_EXHAUSTED,
				SilentCycleCause.ITERATIONS_EXHAUSTED,
				SilentCycleCause.ITERATIONS_EXHAUSTED,
				SilentCycleCause.ITERATIONS_EXHAUSTED
			)
		}
	}

	@Test
	fun `three missed deadlines in a row still open the breaker`() {
		// The twin of the exhausted-loop test (Issue #1714): a timeout is a server failure and feeds the breaker.
		script.add(json(TEXT_ANSWER).setBodyDelay(5, TimeUnit.SECONDS))
		withStack(inferenceTimeout = Duration.ofMillis(200)) { stack ->
			repeat(LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD + 1) { stack.cycle(observation) }

			val breaker = stack.adapter.circuitBreaker
			assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)
			assertThat(breaker.openCount).isEqualTo(1L)
			assertThat(stack.causes()).containsExactly(
				SilentCycleCause.TIMEOUT,
				SilentCycleCause.TIMEOUT,
				SilentCycleCause.TIMEOUT,
				SilentCycleCause.BREAKER_OPEN
			)
		}
	}

	@Test
	fun `a missed deadline is TIMEOUT`() {
		// The inference timeout is 25 times shorter than the throttled body, so runner speed cannot decide it.
		script.add(json(TEXT_ANSWER).setBodyDelay(5, TimeUnit.SECONDS))
		withStack(inferenceTimeout = Duration.ofMillis(200)) { stack ->
			stack.cycle(observation)
			assertThat(stack.causes()).containsExactly(SilentCycleCause.TIMEOUT)
		}
	}

	@Test
	fun `an HTTP error status, a broken stream and an empty body are TRANSPORT`() {
		script.add(json("""{"error":"model not found"}""").setResponseCode(404))
		script.add(json("""{"error":"model not found"}""").setResponseCode(404))
		script.add(
			json(TEXT_ANSWER).setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
		)
		script.add(
			json(TEXT_ANSWER).setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
		)
		script.add(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))
		withStack { stack ->
			repeat(3) { stack.cycle(observation) }
			assertThat(stack.causes()).containsExactly(
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.TRANSPORT
			)
		}
	}

	@Test
	fun `a refused connection is TRANSPORT until the breaker opens, then BREAKER_OPEN`() {
		val closedPort = ServerSocket(0).use { it.localPort }
		withStack(endpoint = "http://127.0.0.1:$closedPort") { stack ->
			repeat(LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD + 2) { stack.cycle(observation) }

			assertThat(stack.causes()).containsExactly(
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.BREAKER_OPEN,
				SilentCycleCause.BREAKER_OPEN
			)
			assertThat(stack.adapter.circuitBreaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)
		}
	}

	@Test
	fun `every silent cycle of a mixed run counts under exactly one cause and the replies are recorded`() {
		serve(CUT_REPLY, TEXT_ANSWER, UNPARSEABLE_CALL, UNPARSEABLE_CALL, TEXT_ANSWER)
		withStack { stack ->
			repeat(4) { stack.cycle(observation) }
			val snapshot = stack.recorder.finish(RunEndCause.NATURAL_COMPLETION)
			val causes = checkNotNull(snapshot.silentCyclesByCause)

			assertThat(causes.values.sum(), name = "causes sum to the silent cycles").isEqualTo(4L)
			assertThat(causes.filterValues { it > 0L }).isEqualTo(
				mapOf(
					SilentCycleCause.THINKING_TRUNCATED.name to 1L,
					SilentCycleCause.NO_TOOL_CALL.name to 2L,
					SilentCycleCause.PARSE_ERROR.name to 1L
				)
			)
			assertThat(CleanRunRule.violations(snapshot), name = "silent cycles do not break a clean run").isEmpty()

			// Five replies: the cut, two text answers, and the unparseable call with its one retry.
			val stats = checkNotNull(snapshot.ollamaReplyStats)
			assertThat(stats.replies).isEqualTo(5L)
			assertThat(stats.evalCount).isNotNull().isEqualTo(ReplyFigureDistribution(p50 = 5L, p95 = 2048L, max = 2048L))
			assertThat(stats.thinkingChars?.max).isEqualTo("Let me think about the queued train".length.toLong())
			assertThat(stats.contentChars?.max).isEqualTo("Nothing to do.".length.toLong())
			assertThat(stats.bySilentCycleCause.getValue(SilentCycleCause.THINKING_TRUNCATED.name))
				.isEqualTo(ReplyFigureSums(1L, 2048L, "Let me think about the queued train".length.toLong(), 0L))
			assertThat(stats.bySilentCycleCause.getValue(SilentCycleCause.NO_TOOL_CALL.name))
				.isEqualTo(ReplyFigureSums(2L, 10L, 0L, 2L * "Nothing to do.".length))
			assertThat(stats.bySilentCycleCause.getValue(SilentCycleCause.PARSE_ERROR.name).replies).isEqualTo(2L)
		}
	}
}
