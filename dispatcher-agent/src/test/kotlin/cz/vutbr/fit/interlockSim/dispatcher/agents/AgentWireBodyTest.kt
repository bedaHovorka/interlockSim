/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertAll
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadShuntingLoopContext
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.Station
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * The raw `/api/chat` bodies of the production agent, byte for byte (Issue #1823): a Koog, Ktor or kotlinx upgrade
 * must not change what the model reads. The agent comes from [KoogAgentFactory] with the surface's real tools, on
 * `vyhybna.xml` and one fixed observation; the model is a scripted [MockWebServer], so no Ollama is needed.
 *
 * Each profile pins two bodies: the first request of a cycle, and the request that carries the model's
 * `approve_train` call and its result. The V2 model thinks, so its scripted reply carries `thinking`. Koog 1.5.0 sends
 * a line feed back in its place (the known gap #1831), and the golden body pins that: a Koog version that sends the
 * text back changes the tested agent, which is a decision of its own. The golden files were recorded on Koog 1.1.1,
 * Kotlin 2.3.20 and JDK 21, with one line feed added at the end of the file, and re-proven byte-equal on Koog 1.5.0
 * (2026-12-26, the CI run of this stack's #1855).
 *
 * Record them again only for a deliberate change of the prompt, the tools or the profile, in that change's own PR;
 * never in a version upgrade: there a difference means that the model gets another input, so find the cause first. A
 * mismatch writes the actual bodies below `build/wire-actual/`.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("The agent's request bodies stay byte-equal (Issue #1823)")
class AgentWireBodyTest : DispatcherKoinTestBase() {
	private companion object {
		const val TRAIN = "Train #1"

		/** The model's thinking as it stands in the JSON: escaped quotes, a line feed and Czech letters. */
		const val THINKING_JSON = """"Approve \"Train #1\".\nThen Červený Újezd is next.""""

		const val APPROVE = """{"function":{"name":"approve_train","arguments":{"trainId":"$TRAIN"}}}"""

		const val REFUSED_CANCEL =
			"""{"function":{"name":"cancel_route","arguments":{"route":"Červený Újezd","emergency":true}}}"""

		/** An `/api/chat` reply with the given JSON parts. */
		fun reply(
			toolCalls: String? = null,
			thinking: String? = null,
			content: String = ""
		): String {
			val fields =
				listOfNotNull(
					""""role":"assistant","content":"$content"""",
					thinking?.let { """"thinking":$it""" },
					toolCalls?.let { """"tool_calls":[$it]""" }
				).joinToString(",")
			return """{"model":"m","message":{$fields},"done":true,"done_reason":"stop",""" +
				""""prompt_eval_count":9,"eval_count":3}"""
		}
	}

	private lateinit var server: MockWebServer
	private val chatBodies = ConcurrentLinkedQueue<String>()

	/** The scripted replies in order; after the last one the model answers in plain text, which ends the cycle. */
	private val script = ConcurrentLinkedQueue<String>()

	private val observation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
			unapprovedTrains = listOf(QueuedTrainObservation(TRAIN, destinationInOutName = "B", entryInOutName = "A")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	@BeforeEach
	fun startServer() {
		server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse {
					if (request.path != "/api/chat") return json("{}")
					chatBodies += request.body.readUtf8()
					return json(script.poll() ?: reply(content = "Done."))
				}
			}
		server.start()
	}

	@AfterEach
	fun stopServer() {
		server.shutdown()
	}

	private fun json(body: String): MockResponse =
		MockResponse().setResponseCode(200).setBody(body).setHeader("Content-Type", "application/json")

	/** Runs one cycle of [profile]'s agent and returns its `/api/chat` bodies in order. */
	private fun bodiesOfOneCycle(profile: DispatcherModelProfile): List<String> =
		loadShuntingLoopContext().use { context ->
			// The first call fixes the order of the entries and exits, and so of the route lines in the V1 prompt.
			context.getInOuts()
			Station.from(context).applyBlockNames()
			val config = OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/')).forProfile(profile)
			val planning =
				DispatchLoopSnapshot(
					queuedTrains = observation.unapprovedTrains,
					innerBlockInputs = emptyList(),
					outerBlockInputs = emptyList(),
					snapshot = observation.snapshot
				)
			val inputs = V2ToolInputs(buildRouteTable(context), { planning })
			val executor = OllamaSimpleExecutor(config)
			try {
				val factory =
					KoogAgentFactory(
						toolRegistry = ToolGroupRegistry(),
						ollamaConfig = config,
						agentService = DefaultAgentService(executor, config),
						perceptionPort =
							mockk<NetworkPerceptionPort> { every { snapshot() } returns observation.snapshot },
						dispatchLoopSensorPort =
							mockk<DispatchLoopSensorPort> { every { getQueuedTrains() } returns observation.unapprovedTrains },
						sinkHolder = SinkHolder(maxActionsPerTick = profile.maxActionsPerTick),
						emissionPoster = RoutingHandOff(),
						promptVariant = profile.promptVariant,
						v2InputsProvider = { inputs },
						promptTokenFactor = profile.promptTokenFactor,
						// The profile's value reaches the pin even when a future change renders the YOUR ROUTES
						// block: the fixed observation holds no live route, so the bytes stay as recorded. The
						// other defaults are safe here on purpose: the prompt states the topology capacity, and
						// the refused emergency call is refused at pre-check before the emergency poster matters.
						routeWarningLeadSimSeconds = profile.warningLeadTimeSimSeconds
					)
				runBlocking { factory.createAgent(context).decideAsync(observation) }
			} finally {
				executor.close()
			}
			chatBodies.toList()
		}

	/**
	 * Writes the actual [bodies] of a cycle below `build/wire-actual/` when they differ from the golden files of
	 * [names], before anything is checked, so that every failure below leaves them; then checks the number of requests,
	 * the tools and every body.
	 */
	private fun assertGoldens(
		names: List<String>,
		bodies: List<String>
	) {
		val actual = bodies.map { "$it\n" }
		val goldens = names.map { javaClass.getResource("/$it")?.readText() }
		if (actual != goldens) {
			val folder = File("build/wire-actual").apply { mkdirs() }
			actual.forEachIndexed { index, body ->
				folder
					.resolve(names.getOrElse(index) { "extra_${index}_${names.firstOrNull() ?: "bodies"}" })
					.writeText(body)
			}
		}
		assertAll {
			assertThat(bodies.size, name = "requests of the cycle").isEqualTo(names.size)
			names.zip(goldens).zip(actual).forEach { (golden, body) ->
				val (name, expected) = golden
				assertThat(expected != null, name = "golden file $name is on the test classpath").isTrue()
				if (expected != null) assertThat(body, name = name).isEqualTo(expected)
				val tools = Json.parseToJsonElement(body).jsonObject["tools"]
				assertThat(tools?.jsonArray?.size ?: 0, name = "tools in $name").isGreaterThan(0)
			}
		}
	}

	/** The shipped profile with the [variant] named here, so another default of a profile does not move the bodies. */
	private fun profileOf(
		profileId: String,
		variant: PromptVariant
	): DispatcherModelProfile = checkNotNull(DispatcherModelProfiles.shipped.byId(profileId)).copy(promptVariant = variant)

	@ParameterizedTest
	@CsvSource("qwen25-7b-instruct, REVISED, V1", "thinkingcap-qwen-dispatcher, V2, V2")
	fun `the first request and the request after a tool result are byte-equal to the golden bodies`(
		profileId: String,
		variant: PromptVariant,
		surface: ToolSurface
	) {
		val profile = profileOf(profileId, variant)
		assertThat(variant.toolSurface, name = "surface of $variant").isEqualTo(surface)
		val thinks = profile.think == true
		assertThat(thinks, name = "$profileId thinks").isEqualTo(surface == ToolSurface.V2)
		script += reply(toolCalls = APPROVE, thinking = if (thinks) THINKING_JSON else null)

		val bodies = bodiesOfOneCycle(profile)

		val prefix = "agent_wire_${surface.name.lowercase()}"
		assertGoldens(listOf("${prefix}_first_golden.json", "${prefix}_after_tool_result_golden.json"), bodies)
	}

	/** Pin of the surface list itself: a new surface must get its own wire-check case or a deliberate edit here. */
	@Test
	fun `every tool surface of the pin is covered`() {
		assertThat(ToolSurface.entries.map { it.name }, name = "tool surfaces").isEqualTo(listOf("V1", "V2"))
	}

	/**
	 * Two calls in one reply, the second refused, with a boolean and a Czech argument; the next reply has a call beside
	 * text, which Koog 1.5.0 drops after a tool result (the known gap #1830), so the cycle ends with two requests.
	 */
	@Test
	fun `an accepted and a refused call of one reply reach the V2 model as the golden body`() {
		script += reply(toolCalls = "$APPROVE,$REFUSED_CANCEL", thinking = THINKING_JSON)
		script += reply(toolCalls = REFUSED_CANCEL, content = "One more call.")

		val bodies = bodiesOfOneCycle(profileOf("thinkingcap-qwen-dispatcher", PromptVariant.V2))

		assertGoldens(listOf("agent_wire_v2_first_golden.json", "agent_wire_v2_after_two_results_golden.json"), bodies)
	}
}
