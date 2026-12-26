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
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.DefaultAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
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
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * Ollama lost mid-run (Issue #1626): the real [KoogAgentPlanAdapter] → [DefaultAgentService] → [OllamaSimpleExecutor]
 * stack runs against a [MockWebServer] that answers until cycle k and drops every connection from then on. The run's
 * [LlmReachabilityBoard] turns the dock line on at cycle k with that cycle's simulated time, keeps it while the causes
 * are `TRANSPORT` or `BREAKER_OPEN`, and the first HTTP reply turns it off. A breaker opened by deadline misses never
 * turns it on. No live Ollama is called.
 */
@DisplayName("Ollama lost mid-run: the unreachable signal (Issue #1626)")
class LlmUnreachableMidRunTest {
	private lateinit var server: MockWebServer

	/** The server drops every connection while this is set; each cycle's own mode is read at its request. */
	@Volatile
	private var dropping = false

	@Volatile
	private var slow = false

	@BeforeEach
	fun setUp() {
		server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse =
					when {
						dropping -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)

						request.path != "/api/chat" -> json("{}")

						// The inference timeout is 25 times shorter than the throttled body.
						slow -> json(TEXT_ANSWER).setBodyDelay(5, TimeUnit.SECONDS)

						else -> json(TEXT_ANSWER)
					}
			}
		server.start()
	}

	@AfterEach
	fun tearDown() {
		server.shutdown()
	}

	private fun json(body: String): MockResponse =
		MockResponse().setResponseCode(200).setBody(body).setHeader("Content-Type", "application/json")

	private class Stack(
		val adapter: KoogAgentPlanAdapter,
		val history: CycleHistory,
		val causes: MutableList<SilentCycleCause?>
	) {
		/** One cycle at [simTime]; returns the board's state after it. */
		fun cycle(simTime: Double): LlmReachability {
			runBlocking { adapter.plan(observationAt(simTime)) }
			return history.reachabilityBoard.latest
		}

		private fun observationAt(simTime: Double) =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY.copy(simTime = simTime),
				unapprovedTrains = listOf(QueuedTrainObservation("Train #1", "A", "B")),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)
	}

	private fun <T> withStack(
		inferenceTimeout: Duration = Duration.ofSeconds(10),
		block: (Stack) -> T
	): T {
		val config = OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/'))
		val executor = OllamaSimpleExecutor(config)
		var agent: KoogDispatchAgent? = null
		var adapter: KoogAgentPlanAdapter? = null
		try {
			val created =
				runBlocking {
					DefaultAgentService(executor, config).createDispatchAgent(
						modelName = config.modelName,
						tools = emptyList(),
						systemPrompt = "You are a test dispatcher."
					)
				}
			agent = created
			val agentFactory = mockk<KoogAgentFactory>()
			coEvery { agentFactory.createAgent(any()) } returns created
			val history = CycleHistory(capacity = 0)
			val planAdapter =
				KoogAgentPlanAdapter(
					agentFactory,
					mockk<DefaultSimulationContext>(),
					inferenceTimeout,
					CorrelationCycleCounter(),
					SinkHolder(),
					cycleHistory = history,
					circuitBreaker = LlmCircuitBreaker(failureThreshold = 3, cooldownSeconds = COOLDOWN_SECONDS)
				)
			adapter = planAdapter
			val causes = mutableListOf<SilentCycleCause?>()
			planAdapter.addTickListener { causes.add(SilentCycleCause.of(it.outcome, it.timeoutNoOpCause)) }
			return block(Stack(planAdapter, history, causes))
		} finally {
			// The agent before the executor it runs on, as ForcedRunawayCostTest closes its adapter chain.
			adapter?.releaseAgent()
			agent?.let { runBlocking { it.close() } }
			executor.close()
		}
	}

	@Test
	fun `from the dropping cycle on the line reads unreachable since its T, and the first reply clears it`() {
		withStack { stack ->
			assertThat(stack.cycle(10.0).unreachableSince, name = "answered cycle").isNull()
			assertThat(stack.cycle(20.0).unreachableSince, name = "answered cycle").isNull()

			dropping = true
			val states = listOf(30.0, 40.0, 50.0, 60.0, 70.0).map { stack.cycle(it) }

			assertThat(stack.causes.drop(2), name = "causes from cycle k on").containsExactly(
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.TRANSPORT,
				SilentCycleCause.BREAKER_OPEN,
				SilentCycleCause.BREAKER_OPEN
			)
			assertThat(states.map { it.unreachableSince }, name = "unreachable since").isEqualTo(List(5) { 30.0 })
			assertThat(states.last().outages, name = "outages: one Warnings entry").isEqualTo(1)

			// Ollama is back; the breaker probes after its cooldown and the reply turns the line off.
			dropping = false
			val back = stack.cycle(50.0 + COOLDOWN_SECONDS + 10.0)
			assertThat(back.unreachableSince, name = "after the first reply").isNull()
			assertThat(back.outages, name = "still one outage").isEqualTo(1)
		}
	}

	@Test
	fun `a breaker opened by deadline misses never turns the line on`() {
		slow = true
		withStack(inferenceTimeout = Duration.ofMillis(200)) { stack ->
			val states = listOf(10.0, 20.0, 30.0, 40.0).map { stack.cycle(it) }

			assertThat(stack.causes, name = "causes").containsExactly(
				SilentCycleCause.TIMEOUT,
				SilentCycleCause.TIMEOUT,
				SilentCycleCause.TIMEOUT,
				SilentCycleCause.BREAKER_OPEN
			)
			assertThat(states.map { it }, name = "board").isEqualTo(List(4) { LlmReachability.REACHABLE })
		}
	}

	private companion object {
		const val COOLDOWN_SECONDS = 30.0
		const val MODEL_NAME = "qwen2.5:7b-instruct"
		const val TEXT_ANSWER =
			"""{"model":"$MODEL_NAME","message":{"role":"assistant","content":"Nothing to do."},"done":true,""" +
				""""done_reason":"stop","prompt_eval_count":900,"eval_count":5}"""
	}
}
