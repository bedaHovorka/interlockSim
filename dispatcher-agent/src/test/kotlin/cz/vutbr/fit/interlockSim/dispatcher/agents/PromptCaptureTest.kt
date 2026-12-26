/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis       2006/2007
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1727): the diagnostic capture of V2 cycles.
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * The capture switch of Issue #1727: off by default, and with a directory named it writes `system.txt` and, per cycle,
 * the message, the model's reply, the tool results and the silent cause. The end-to-end case runs the real
 * adapter, agent service and executor against a [MockWebServer]; no live Ollama is called.
 */
class PromptCaptureTest {
	@Test
	fun `the capture is off without the property and off for a blank one`() {
		assertThat(PromptCapture.fromProperties { null }).isNull()
		assertThat(PromptCapture.fromProperties { "  " }).isNull()
		assertThat(PromptCapture.fromProperties { if (it == PromptCapture.PROP_DIR) "/tmp/x" else null }).isNotNull()
	}

	@Test
	fun `a path that is not usable switches the capture off instead of failing`() {
		assertThat(PromptCapture.fromProperties { if (it == PromptCapture.PROP_DIR) "bad\u0000path" else null }).isNull()
	}

	@Test
	fun `two runs never share a run directory, even when a process holds the next name`(
		@TempDir dir: Path
	) {
		val capture = PromptCapture(dir)
		// Two processes of one container grid can stamp the same second with the same pid and start at the same n,
		// so a run directory is allocated exclusively: a name another process holds is never reused (Issue #1727).
		Files.createDirectory(dir.resolve("run-T-p1-1"))

		val taken = capture.beginRun("T", 1L).dir

		assertThat(taken.parent).isEqualTo(dir)
		assertThat(Files.exists(taken), name = "the run directory exists").isTrue()
		// The per-JVM counter names the directories of this JVM; the held name is never reused either way.
		assertThat(taken.fileName.toString(), name = "a per-JVM counter name").startsWith("run-T-p1-")
		assertThat(taken.fileName.toString(), name = "the held name stays held").isNotEqualTo("run-T-p1-1")
	}

	@Test
	fun `two runs of one JVM keep their own directory, system prompt and cycle numbers`(
		@TempDir dir: Path
	) {
		val capture = PromptCapture(dir)
		val first = capture.beginRun()
		val second = capture.beginRun()

		for ((run, tag) in listOf(first to "first", second to "second")) {
			val cycle = run.beginCycle()
			cycle.recordSystem("system of the $tag run")
			cycle.recordMessage("message of the $tag run")
			cycle.finish(null)
		}

		assertThat(first.dir == second.dir, name = "one directory per run").isEqualTo(false)
		assertThat(Files.readString(first.dir.resolve("system.txt"))).isEqualTo("system of the first run")
		assertThat(Files.readString(second.dir.resolve("system.txt"))).isEqualTo("system of the second run")
		assertThat(Files.readString(first.dir.resolve("message-0001.txt"))).isEqualTo("message of the first run")
		assertThat(Files.readString(second.dir.resolve("message-0001.txt"))).isEqualTo("message of the second run")
		assertThat(Files.list(dir).use { it.count() }, name = "run directories").isEqualTo(2L)
	}

	@Test
	fun `a cycle writes its message, replies, tool results and silent cause into its run directory`(
		@TempDir dir: Path
	) {
		val run = PromptCapture(dir).beginRun()
		val cycle = run.beginCycle()
		cycle.recordSystem("the system prompt")
		cycle.recordSystem("a second write is not done")
		cycle.recordMessage("the cycle message")
		val body =
			"""{"message":{"role":"assistant","content":"c","thinking":"t","tool_calls":[{"function":{"name":"x"}}]},"done":true}"""
		cycle.recordParsedReply((Json.parseToJsonElement(body) as? JsonObject)?.get("message"), body)
		cycle.recordToolResult("set_route", mapOf("train" to "T1"), "route set", ok = true)

		cycle.finish(SilentCycleCause.NO_TOOL_CALL)

		assertThat(run.dir.parent).isEqualTo(dir)
		assertThat(Files.readString(run.dir.resolve("system.txt"))).isEqualTo("the system prompt")
		assertThat(Files.readString(run.dir.resolve("message-0001.txt"))).isEqualTo("the cycle message")
		val reply = Files.readString(run.dir.resolve("reply-0001.json"))
		assertThat(reply).contains("\"thinking\": \"t\"")
		assertThat(reply).contains("tool_calls")
		assertThat(
			Files.readString(run.dir.resolve("tool-results-0001.txt"))
		).contains("set_route(train=T1) -> ok: route set")
		assertThat(Files.readString(run.dir.resolve("silent-0001.txt"))).isEqualTo("NO_TOOL_CALL\n")
	}

	@Test
	fun `a cycle that was not silent says none and the next cycle takes the next number`(
		@TempDir dir: Path
	) {
		val run = PromptCapture(dir).beginRun()
		run.beginCycle().finish(null)
		run.beginCycle().finish(null)

		assertThat(Files.readString(run.dir.resolve("silent-0001.txt"))).isEqualTo("none\n")
		assertThat(Files.exists(run.dir.resolve("silent-0002.txt"))).isEqualTo(true)
	}

	@Test
	fun `a real cycle through the adapter, the agent service and the executor is captured`(
		@TempDir dir: Path
	) {
		val server =
			scriptedServer(
				"""{"model":"m","message":{"role":"assistant","content":"","thinking":"look first",""" +
					""""tool_calls":[{"function":{"name":"inspect_station","arguments":{}}}]},""" +
					""""done":true,"done_reason":"stop","prompt_eval_count":900,"eval_count":12}""",
				"""{"model":"m","message":{"role":"assistant","content":"Nothing to do."},""" +
					""""done":true,"done_reason":"stop","prompt_eval_count":900,"eval_count":5}"""
			)
		val dispatcher = runBlocking { dispatchAdapter(PromptCapture(dir), server) }
		var adapter: KoogAgentPlanAdapter? = null
		try {
			val planAdapter = dispatcher.first
			adapter = planAdapter
			val ticks = mutableListOf<TickRecord>()
			planAdapter.addTickListener { ticks.add(it) }

			runBlocking { planAdapter.plan(dispatchObservation()) }

			val runDir = Files.list(dir).use { it.toList().single() }
			assertThat(Files.readString(runDir.resolve("system.txt"))).contains("You are a test dispatcher.")
			assertThat(Files.readString(runDir.resolve("message-0001.txt"))).contains("Train #1")
			val reply = Files.readString(runDir.resolve("reply-0001.json"))
			assertThat(reply).contains("look first")
			assertThat(reply).contains("Nothing to do.")
			assertThat(Files.readString(runDir.resolve("tool-results-0001.txt"))).contains("inspect_station() -> ok: all quiet")
			val tick = ticks.single()
			val expectedCause = SilentCycleCause.of(tick.outcome, tick.timeoutNoOpCause)?.name ?: "none"
			assertThat(Files.readString(runDir.resolve("silent-0001.txt"))).isEqualTo("$expectedCause\n")
		} finally {
			adapter?.releaseAgent()
			dispatcher.second.close()
			server.shutdown()
		}
	}

	@Test
	fun `a run stopped mid-inference writes its captured cycle marked interrupted`(
		@TempDir dir: Path
	) {
		val chatSeen = AtomicBoolean(false)
		val server =
			MockWebServer().apply {
				// No answer on /api/chat at all: the run's stop must cancel the inference in flight, and the capture
				// is written out before the cancellation propagates (Issue #1727).
				dispatcher =
					object : MockDispatcher() {
						override fun dispatch(request: RecordedRequest): MockResponse {
							if (request.path == "/api/chat") chatSeen.set(true)
							return if (request.path == "/api/chat") {
								MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
							} else {
								MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("{}")
							}
						}
					}
				start()
			}
		val dispatcher = runBlocking { dispatchAdapter(PromptCapture(dir), server) }
		var adapter: KoogAgentPlanAdapter? = null
		try {
			val planAdapter = dispatcher.first
			adapter = planAdapter

			runBlocking {
				// The waiting test thread and the run's coroutine share this runBlocking dispatcher, so the run
				// goes on its own thread - a launch on the blocked dispatcher would never start.
				val plan = launch(Dispatchers.IO) { val _ = runCatching { planAdapter.plan(dispatchObservation()) } }
				waitUntil { chatSeen.get() }
				// The cycle message is recorded before its request leaves; a beat for the recorder, then the stop.
				Thread.sleep(300)
				plan.cancelAndJoin()
			}

			val runDir = Files.list(dir).use { it.toList().single() }
			assertThat(Files.readString(runDir.resolve("silent-0001.txt"))).isEqualTo("interrupted\n")
			assertThat(Files.readString(runDir.resolve("message-0001.txt"))).contains("Train #1")
		} finally {
			adapter?.releaseAgent()
			dispatcher.second.close()
			server.shutdown()
		}
	}

	/** The mock Ollama that answers each /api/chat with the next scripted body, and nothing else with `{}`. */
	private fun scriptedServer(vararg bodies: String): MockWebServer {
		val scripted = ConcurrentLinkedQueue(bodies.toList())
		val server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse =
					MockResponse()
						.setResponseCode(200)
						.setHeader("Content-Type", "application/json")
						.setBody(if (request.path == "/api/chat") scripted.poll().orEmpty() else "{}")
			}
		server.start()
		return server
	}

	/** The real plan adapter on [capture], with its agent on a mock Ollama at [server]'s endpoint. */
	private suspend fun dispatchAdapter(
		capture: PromptCapture,
		server: MockWebServer
	): Pair<KoogAgentPlanAdapter, OllamaSimpleExecutor> {
		val config = OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/'))
		val executor = OllamaSimpleExecutor(config)
		val agent =
			DefaultAgentService(executor, config).createDispatchAgent(
				modelName = config.modelName,
				tools = listOf(inspectTool()),
				systemPrompt = "You are a test dispatcher."
			)
		val factory = mockk<KoogAgentFactory>()
		coEvery { factory.createAgent(any()) } returns agent
		return KoogAgentPlanAdapter(
			factory,
			mockk<DefaultSimulationContext>(),
			Duration.ofSeconds(10),
			CorrelationCycleCounter(),
			SinkHolder(),
			promptCapture = capture
		) to executor
	}

	/** The station-inspection tool the test agent may call, answering `all quiet` without touching the sim. */
	private fun inspectTool() =
		object : DomainTool {
			override val name = "inspect_station"
			override val description = "Reads the station state (test double)."
			override val parameters = emptyList<DomainToolParameter>()

			override suspend fun execute(args: Map<String, Any?>): ToolResult = ToolResult.Success("all quiet")
		}

	/** One train waiting for the dispatcher, the observation the test plans on. */
	private fun dispatchObservation() =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
			unapprovedTrains = listOf(QueuedTrainObservation("Train #1", "A", "B")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	/** Polls [condition] until it holds; the adapter's inference timeout is the guard. */
	private fun waitUntil(condition: () -> Boolean) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
		assertThat(condition(), name = "the wait ended").isTrue()
	}
}
