/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryDeadlineQuery
import cz.vutbr.fit.interlockSim.context.navigation.HeldRoute
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageParts
import cz.vutbr.fit.interlockSim.dispatcher.agents.DefaultAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.EmittedActionSink
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptBudget
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.agents.V2SystemPrompt
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.executor.ToolCallTextRemovingPromptExecutor
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerTickListener
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.exceptions.DispatcherIdleException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.paths.PathInfo
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.SemaphoreReading
import cz.vutbr.fit.interlockSim.ports.SwitchReading
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.armCommandExecution
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * The V2 tools on the wired LLM arm (Issue #1588, acceptance criterion "a wired CI test (MockWebServer) on V2"): the
 * real [KoogAgentPlanAdapter] → [DefaultAgentService] → [OllamaSimpleExecutor] stack, against a [MockWebServer]
 * whose scripted model calls `approve_train`, `set_route` (the NEXT SECTION target), `renew_route` and
 * `cancel_route` (a live route of the published snapshot), with the V2 tools of [ToolGroupRegistry.assembleV2Tools],
 * the routing hand-off, the routing thread and the routed drain of a `shuntingLoop` run, paced by [RoutedLockStep].
 *
 * It pins: the three V2 tools reach the drain with author `LLM` and stamps O ≤ N ≤ D; each parent has one outcome
 * (#1572); a `set_route` whose precondition changed between N and D (a section of the planned route is taken by
 * another train before the post) is refused `PRECONDITION_CHANGED` at commit. No live Ollama is called; it runs
 * alone with `CI=true OLLAMA_BASE_URL=http://127.0.0.1:9` too.
 *
 * **Reading the hold port off the simulation thread.** `DefaultTrainLifecyclePort.isHeld` is simulation-thread
 * only (a plain map). The scripted model reads it in [nextCall], on the MockWebServer thread inside a cycle, and
 * the tests read it after `V2Run.start` returns. Both rely on the lock-step happens-before: in a cycle the
 * simulation thread is parked in [RoutedLockStep.step], which it entered after its drain and leaves only after the
 * cycle is over, both under the lock-step's lock, so every write of the port happens-before the read and none
 * runs beside it; `V2Run.start` returns only when the run is over. Without [RoutedLockStep] these reads would race.
 */
class V2ToolsWiredRunCiTest : DispatcherKoinTestBase() {
	private lateinit var server: MockWebServer
	private val toolCallIds = AtomicInteger()

	/** Supplies the scripted model's next tool call from the run's live state; set per test. */
	@Volatile
	private var nextCall: () -> String? = { null }

	/** Supplies the scripted model's reply to a tool result; `null` ends the cycle with plain text (Issue #1830). */
	@Volatile
	private var nextFollowUp: (toolResult: String) -> String? = { null }

	/** Supplies the scripted JSON-plan answer's actions from the run's live state (Issue #1632); set per test. */
	@Volatile
	private var nextPlan: () -> List<JsonObject> = { emptyList() }

	/** The JSON-plan request bodies and the action lists answered to them, in order (Issue #1632). */
	private val jsonPlanBodies = CopyOnWriteArrayList<String>()
	private val jsonPlans = CopyOnWriteArrayList<List<JsonObject>>()

	@BeforeEach
	fun startServer() {
		server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse {
					if (request.path != "/api/chat") return json("{}")
					val body = request.body.readUtf8()
					// Issue #1632: a JSON-plan request (it carries `format`) is one whole cycle, answered by one plan.
					if (Json.parseToJsonElement(body).jsonObject.containsKey("format")) {
						jsonPlanBodies += body
						val plan = nextPlan()
						jsonPlans += plan
						val content = JsonObject(mapOf("actions" to JsonArray(plan))).toString()
						return json(chat("""{"role":"assistant","content":${JsonPrimitive(content)}}"""))
					}
					// The turn after a tool result (inlined as "Tool x returned", ToolResultInliningPromptExecutor) ends
					// the cycle with plain text unless [nextFollowUp] is set; the cycle's first turn gets one call.
					val last = lastContent(body).orEmpty()
					val call = if (TOOL_RESULT.containsMatchIn(last)) nextFollowUp(last) else nextCall()
					return json(if (call == null) chat("""{"role":"assistant","content":"Done."}""") else call)
				}
			}
		server.start()
	}

	@AfterEach
	fun stopServer() {
		server.shutdown()
	}

	/** The content of the last message of an `/api/chat` request body. */
	private fun lastContent(body: String): String? =
		Json
			.parseToJsonElement(body)
			.jsonObject["messages"]
			?.jsonArray
			?.lastOrNull()
			?.jsonObject
			?.get("content")
			?.jsonPrimitive
			?.content

	private fun json(body: String): MockResponse =
		MockResponse().setResponseCode(200).setBody(body).setHeader("Content-Type", "application/json")

	private fun chat(message: String): String =
		"""{"model":"$MODEL","message":$message,"done":true,"done_reason":"stop","prompt_eval_count":900,"eval_count":5}"""

	private fun toolCall(
		name: String,
		arguments: String,
		content: String = ""
	): String =
		chat(
			"""{"role":"assistant","content":${JsonPrimitive(content)},""" +
				""""tool_calls":[{"id":"c${toolCallIds.incrementAndGet()}",""" +
				""""function":{"name":"$name","arguments":$arguments}}]}"""
		)

	@Test
	fun `set_route, renew_route and cancel_route reach the drain from the model, one outcome per parent`() {
		val run = wire()
		val drained = { type: Class<*> ->
			run.pipeline.stamps
				.stamps()
				.any { type.isInstance(it.parent) }
		}
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val routes = snapshot.snapshot.routes
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active =
				snapshot.snapshot.trainPerceptions
					.firstOrNull()
					?.trainId
			val unentered = routes.firstOrNull { !it.entered }
			val hop = active?.let { run.nextHopTarget(it) }
			when {
				active == null && queued != null -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				routes.isNotEmpty() && !drained(HighLevelCommand.RenewRoute::class.java) -> {
					toolCall("renew_route", """{"route":"${routes.first().routeId}"}""")
				}

				unentered != null && !drained(HighLevelCommand.CancelRoute::class.java) -> {
					toolCall("cancel_route", """{"route":"${unentered.routeId}"}""")
				}

				active != null && hop != null -> {
					toolCall("set_route", """{"train":"$active","target":"$hop"}""")
				}

				else -> {
					null
				}
			}
		}

		run.start()

		val stamps = run.pipeline.stamps.stamps()
		listOf(HighLevelCommand.SetRoute::class, HighLevelCommand.RenewRoute::class, HighLevelCommand.CancelRoute::class)
			.forEach { type ->
				val ofType = stamps.filter { type.isInstance(it.parent) }
				assertThat(ofType, name = "${type.simpleName} stamps").isNotEmpty()
				ofType.forEach { stamp ->
					assertThat(stamp.command.author, name = "author").isEqualTo(ActionAuthor.LLM)
					assertThat(stamp.observedTick <= stamp.snapshotTick && stamp.snapshotTick <= stamp.drainTick, name = "O<=N<=D")
						.isTrue()
				}
			}
		assertThat(
			run.commandOutcomes().any { it.call.startsWith("set_route(") && it.routeId?.matches(Regex("R\\d+")) == true },
			name = "a granted set_route line names its route id"
		).isTrue()
		run.outcomesPerParent().forEach { (id, count) -> assertThat(count, name = "outcomes of $id").isEqualTo(1) }
	}

	/** Issue #1830: such a call was dropped, see [ToolCallTextRemovingPromptExecutor]. */
	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `a set_route beside text in the reply to a refused call reaches the drain`(toolMode: ToolMode) {
		val run = wire(toolMode = toolMode)
		val corrected = AtomicReference<String?>(null)
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active =
				snapshot.snapshot.trainPerceptions
					.firstOrNull()
					?.trainId
			val hop = active?.let { run.nextHopTarget(it) }
			when {
				active == null && queued != null -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				active != null && hop != null -> {
					corrected.set("""{"train":"$active","target":"$hop"}""")
					toolCall("set_route", """{"train":"$active","target":"nowhere"}""")
				}

				else -> {
					null
				}
			}
		}
		nextFollowUp = { corrected.getAndSet(null)?.let { toolCall("set_route", it, content = "I correct the target.") } }

		// A run that loses every command ends by the idle bound; the lost command is what this test reports.
		val end = runCatching { run.start() }.exceptionOrNull()

		val stamps = run.stampsOf(HighLevelCommand.SetRoute::class.java)
		assertThat(stamps, name = "set_route stamps (run end: $end)").isNotEmpty()
		assertThat(end, name = "run end").isNull()
		stamps.forEach { assertThat(it.command.author, name = "author").isEqualTo(ActionAuthor.LLM) }
	}

	/** Issue #1830: now that such a call runs, a second target for the same train must not replace the first route. */
	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `another target beside text for the same train leaves the first route in place`(toolMode: ToolMode) {
		val run = wire(holds = true, toolMode = toolMode)
		val train = AtomicReference<String?>(null)
		val targets = AtomicReference<List<String>>(emptyList())
		val second = AtomicReference<String?>(null)
		val routeIdsLater = CopyOnWriteArrayList<String>()
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			if (train.get() != null) routeIdsLater += snapshot.snapshot.routes.map { it.routeId }
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active =
				snapshot.snapshot.trainPerceptions
					.firstOrNull()
					?.trainId
			val hops = active?.let { run.nextHopTargets(it) }.orEmpty()
			when {
				active == null && queued != null -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				active != null && train.get() == null && hops.size > 1 -> {
					train.set(active)
					targets.set(hops.take(2))
					second.set("""{"train":"$active","target":"${hops[1]}"}""")
					toolCall("set_route", """{"train":"$active","target":"${hops[0]}"}""")
				}

				else -> {
					null
				}
			}
		}
		nextFollowUp = { second.getAndSet(null)?.let { toolCall("set_route", it, content = "Or the other one.") } }

		run.start()

		val stamps = run.stampsOf(HighLevelCommand.SetRoute::class.java)
		val commands = stamps.map { it.parent as HighLevelCommand.SetRoute }
		assertThat(commands.map { it.train to it.target }, name = "set_route commands")
			.isEqualTo(targets.get().map { checkNotNull(train.get()) to it })
		assertThat(stamps.map { codeOf(it.result) }, name = "denial codes")
			.isEqualTo(listOf(null, DenialCode.PRECONDITION_CHANGED))
		val firstRouteId = checkNotNull(run.commandOutcomes().first().routeId) { "the first set_route got no route id" }
		assertThat(routeIdsLater, name = "routes of the later cycles").contains(firstRouteId)
	}

	/** What a `set_route` commit leaves in the kernel. */
	private data class Held(
		val routes: List<HeldRoute>,
		/** The same routes as the dispatcher reads them, with their point names. */
		val readings: List<RouteReading>,
		val path: PathInfo?,
		val switches: List<SwitchReading>,
		val signals: List<SemaphoreReading>,
		val expiresAt: Double?
	)

	/** A repeat beside text runs now (Issue #1830): the second commit must change nothing on the ground. */
	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `a repeated set_route beside text leaves route, switches, signals and expiry as they were`(toolMode: ToolMode) {
		val states = CopyOnWriteArrayList<Held>()
		val asked = AtomicReference<Pair<String, String>?>(null)
		val repeats = ConcurrentLinkedQueue<Pair<String, String>>()
		lateinit var run: V2Run
		run =
			wire(holds = true, toolMode = toolMode, afterRequestRoute = { train ->
				if (train == asked.get()?.first) states += run.heldState(train)
			})
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active =
				snapshot.snapshot.trainPerceptions
					.firstOrNull()
					?.trainId
			val hop = active?.let { run.nextHopTarget(it) }
			when {
				active == null && queued != null -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				active != null && hop != null && asked.get() == null -> {
					asked.set(active to hop)
					val arguments = """{"train":"$active","target":"$hop"}"""
					repeats += "set_route" to arguments
					toolCall("set_route", arguments)
				}

				else -> {
					null
				}
			}
		}
		nextFollowUp = { repeats.poll()?.let { (tool, arguments) -> toolCall(tool, arguments, content = "Again.") } }

		run.start()

		val (train, target) = checkNotNull(asked.get()) { "no set_route was asked" }
		// The second command's commit result is not pinned: an idempotent re-commit and a refusal at the drain are
		// both correct today, and #1949 plans to refuse exactly this repeat. What is pinned: both commands reach
		// one drain, and the kernel state that the first commit set still stands after the second.
		val stamps =
			run
				.stampsOf(HighLevelCommand.SetRoute::class.java)
				.filter { it.observedTick == run.stampsOf(HighLevelCommand.SetRoute::class.java).first().observedTick }
		assertThat(stamps.map { it.parent }, name = "commands of the cycle")
			.isEqualTo(List(2) { HighLevelCommand.SetRoute(train, target) })
		assertThat(stamps.map { it.drainTick }.distinct().size, name = "drains").isEqualTo(1)
		val (first, second) = states[0] to states[1]
		assertThat(first.readings.filter { it.trainId == train && it.toName == target }, name = "routes to $target")
			.hasSize(1)
		assertThat(first.path, name = "path info").isNotNull()
		assertThat(second.routes, name = "held routes").isEqualTo(first.routes)
		assertThat(second.path, name = "path info").isEqualTo(first.path)
		assertThat(second.switches, name = "switches").isEqualTo(first.switches)
		assertThat(second.signals, name = "signals").isEqualTo(first.signals)
		assertThat(second.expiresAt, name = "expiresAt").isEqualTo(first.expiresAt)
	}

	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `a repeated approve_train beside text admits and activates the train once`(toolMode: ToolMode) {
		val run = wire(holds = true, toolMode = toolMode)
		val activations = CopyOnWriteArrayList<String>()
		run.context.onTrainJourneyEvent { if (it is TrainJourneyEvent.Admitted) activations += it.trainId }
		val asked = AtomicReference<String?>(null)
		val repeats = ConcurrentLinkedQueue<Pair<String, String>>()
		val approvedAfter = AtomicReference<Int?>(null)
		val queuedAfter = AtomicReference<Boolean?>(null)
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val train = asked.get()
			val drained = run.stampsOf(HighLevelCommand.ApproveTrain::class.java).firstOrNull()?.drainTick
			if (train != null && drained != null && snapshot.tick > drained && approvedAfter.get() == null) {
				approvedAfter.set(run.loop.getApprovedTrains().count { it.name == train })
				queuedAfter.set(snapshot.queuedTrains.any { it.trainId == train })
			}
			if (train == null && queued != null) {
				asked.set(queued)
				val arguments = """{"trainId":"$queued"}"""
				repeats += "approve_train" to arguments
				toolCall("approve_train", arguments)
			} else {
				null
			}
		}
		nextFollowUp = { repeats.poll()?.let { (tool, arguments) -> toolCall(tool, arguments, content = "Again.") } }

		// The model sets no route, so the run may end by the idle bound.
		val end = runCatching { run.start() }.exceptionOrNull()

		val train = checkNotNull(asked.get()) { "no approve_train was asked" }
		val stamps = run.stampsOf(HighLevelCommand.ApproveTrain::class.java)
		assertThat(stamps.map { it.parent }, name = "commands")
			.isEqualTo(List(2) { HighLevelCommand.ApproveTrain(train) })
		assertThat(approvedAfter.get(), name = "read after the drain (run end: $end)").isNotNull()
		assertThat(approvedAfter.get(), name = "times in the approved trains").isEqualTo(1)
		assertThat(queuedAfter.get(), name = "still queued").isEqualTo(false)
		assertThat(activations.filter { it == train }, name = "activations").hasSize(1)
	}

	@ParameterizedTest
	@EnumSource(ToolMode::class, names = ["INLINED_TOOL_CALLS", "NATIVE_TOOL_RESULTS"])
	fun `a different command after a repeat is carried out within the action cap`(toolMode: ToolMode) {
		val run = wire(holds = true, toolMode = toolMode)
		val activations = CopyOnWriteArrayList<String>()
		run.context.onTrainJourneyEvent { if (it is TrainJourneyEvent.Admitted) activations += it.trainId }
		val asked = AtomicReference<Pair<String, String>?>(null)
		val followUps = ConcurrentLinkedQueue<Pair<String, String>>()
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active =
				snapshot.snapshot.trainPerceptions
					.firstOrNull()
					?.trainId
			val hop = active?.let { run.nextHopTarget(it) }
			when {
				active == null && queued != null -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				queued != null && active != null && hop != null && asked.get() == null -> {
					asked.set(active to queued)
					val arguments = """{"train":"$active","target":"$hop"}"""
					followUps += "set_route" to arguments
					followUps += "approve_train" to """{"trainId":"$queued"}"""
					toolCall("set_route", arguments)
				}

				else -> {
					null
				}
			}
		}
		nextFollowUp = { followUps.poll()?.let { (tool, arguments) -> toolCall(tool, arguments, content = "Next.") } }

		val end = runCatching { run.start() }.exceptionOrNull()

		val (_, waiting) = checkNotNull(asked.get()) { "no cycle had an active and a queued train" }
		val routeStamps = run.stampsOf(HighLevelCommand.SetRoute::class.java)
		assertThat(routeStamps, name = "set_route stamps (run end: $end)").isNotEmpty()
		val cycle = routeStamps.first().observedTick
		val approval =
			run.stampsOf(HighLevelCommand.ApproveTrain::class.java).single { it.observedTick == cycle }
		assertThat(run.stampsOf(HighLevelCommand.SetRoute::class.java).count { it.observedTick == cycle }, name = "set_route")
			.isEqualTo(2)
		assertThat(approval.parent, name = "the different command").isEqualTo(HighLevelCommand.ApproveTrain(waiting))
		assertThat(approval.result, name = "its result").isEqualTo(CommitResult.Admitted)
		assertThat(activations.filter { it == waiting }, name = "activations").hasSize(1)
	}

	@Test
	fun `a set_route whose section is taken between N and D is refused PRECONDITION_CHANGED`() {
		val run = wire(intrude = true)
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active =
				snapshot.snapshot.trainPerceptions
					.firstOrNull()
					?.trainId
			val hop = active?.let { run.nextHopTarget(it) }
			when {
				active == null && queued != null -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				active != null && hop != null && !run.intruded() -> {
					toolCall("set_route", """{"train":"$active","target":"$hop"}""")
				}

				else -> {
					null
				}
			}
		}

		run.start()

		val results =
			run.pipeline.stamps
				.stamps()
				.filter { it.parent is HighLevelCommand.SetRoute }
				.map { it.result }
		assertThat(
			results.any { codeOf(it) == DenialCode.PRECONDITION_CHANGED },
			name = "a PRECONDITION_CHANGED set_route among $results"
		).isTrue()
		assertThat(
			run.commandOutcomes().any { it.call.startsWith("set_route(") && it.denial?.code == DenialCode.PRECONDITION_CHANGED },
			name = "its outcome line"
		).isTrue()
	}

	@Test
	fun `hold_train then release_hold reach the drain from the model and the held train leaves after the release`() {
		val run = wire(holds = true)
		val holdPort = checkNotNull(run.execution).holdPort
		val heldRef = AtomicReference<String?>(null)
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active = snapshot.snapshot.trainPerceptions.map { it.trainId }
			val held = heldRef.get()
			val hold = if (held == null && active.size >= 2) run.validHold() else null
			val holdDone = run.stampsOf(HighLevelCommand.HoldTrain::class.java).any { it.result == CommitResult.Held }
			val released = run.stampsOf(HighLevelCommand.ReleaseHold::class.java).isNotEmpty()
			val mover = active.firstOrNull { it != held || released }?.let { it to run.nextHopTarget(it) }
			when {
				hold != null -> {
					heldRef.set(hold.train)
					toolCall("hold_train", """{"train":"${hold.train}","for_train":"${hold.forTrain}","clear_of":"${hold.clearOf}"}""")
				}

				held != null && holdDone && !released -> {
					toolCall("release_hold", """{"train":"$held"}""")
				}

				queued != null && active.size < 2 -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				mover?.second != null -> {
					toolCall("set_route", """{"train":"${mover.first}","target":"${mover.second}"}""")
				}

				else -> {
					null
				}
			}
		}

		run.start()

		val train = checkNotNull(heldRef.get()) { "the scripted model found no valid hold" }
		val holdStamps = run.stampsOf(HighLevelCommand.HoldTrain::class.java)
		val releaseStamps = run.stampsOf(HighLevelCommand.ReleaseHold::class.java)
		assertThat(holdStamps.map { it.result }, name = "hold results").isEqualTo(listOf(CommitResult.Held))
		assertThat(releaseStamps.size, name = "release stamps").isEqualTo(1)
		(holdStamps + releaseStamps).forEach { stamp ->
			assertThat(stamp.command.author, name = "author").isEqualTo(ActionAuthor.LLM)
			assertThat(stamp.observedTick <= stamp.snapshotTick && stamp.snapshotTick <= stamp.drainTick, name = "O<=N<=D")
				.isTrue()
		}
		val releasedAt = releaseStamps.single().drainTick
		assertThat(
			run.stampsOf(HighLevelCommand.SetRoute::class.java).any {
				(it.parent as HighLevelCommand.SetRoute).train == train &&
					it.drainTick > releasedAt &&
					(it.result as? CommitResult.RouteRequested)?.result is RouteRequestResult.Reserved
			},
			name = "the held train gets a route after the release"
		).isTrue()
		assertThat(holdPort.isHeld(train), name = "still held at the end").isEqualTo(false)
		run.outcomesPerParent().forEach { (id, count) -> assertThat(count, name = "outcomes of $id").isEqualTo(1) }
	}

	@Test
	fun `a hold ends by itself once for_train has cleared clear_of, with no release_hold`() {
		val run = wire(holds = true)
		val holdPort = checkNotNull(run.execution).holdPort
		val heldRef = AtomicReference<String?>(null)
		val heldSeen = AtomicBoolean(false)
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active = snapshot.snapshot.trainPerceptions.map { it.trainId }
			val held = heldRef.get()
			val hold = if (held == null && active.size >= 2) run.validHold() else null
			held?.let { if (holdPort.isHeld(it)) heldSeen.set(true) }
			val holdEnded = heldSeen.get() && held?.let { !holdPort.isHeld(it) } == true
			val mover = active.firstOrNull { it != held || holdEnded }?.let { it to run.nextHopTarget(it) }
			when {
				hold != null -> {
					heldRef.set(hold.train)
					toolCall("hold_train", """{"train":"${hold.train}","for_train":"${hold.forTrain}","clear_of":"${hold.clearOf}"}""")
				}

				queued != null && active.size < 2 -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				mover?.second != null -> {
					toolCall("set_route", """{"train":"${mover.first}","target":"${mover.second}"}""")
				}

				else -> {
					null
				}
			}
		}

		run.start()

		val train = checkNotNull(heldRef.get()) { "the scripted model found no valid hold" }
		assertThat(run.stampsOf(HighLevelCommand.HoldTrain::class.java).map { it.result }, name = "hold results")
			.isEqualTo(listOf(CommitResult.Held))
		assertThat(run.stampsOf(HighLevelCommand.ReleaseHold::class.java).size, name = "release_hold calls").isEqualTo(0)
		assertThat(heldSeen.get(), name = "the hold was in force").isTrue()
		assertThat(holdPort.isHeld(train), name = "the hold ended by itself").isEqualTo(false)
	}

	@Test
	fun `a hold the model never releases ends the run by the idle bound with the train still held`() {
		val run = wire(holds = true)
		val holdPort = checkNotNull(run.execution).holdPort
		val heldRef = AtomicReference<String?>(null)
		val heldAtLastCycle = AtomicBoolean(false)
		nextCall = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active = snapshot.snapshot.trainPerceptions.map { it.trainId }
			val held = heldRef.get()
			if (held != null) heldAtLastCycle.set(holdPort.isHeld(held))
			// The for_train is a queued train that is never admitted, so the hold never ends by itself.
			val hold = if (held == null && active.size == 1) run.validHold(forQueued = true) else null
			when {
				hold != null -> {
					heldRef.set(hold.train)
					toolCall("hold_train", """{"train":"${hold.train}","for_train":"${hold.forTrain}","clear_of":"${hold.clearOf}"}""")
				}

				active.isEmpty() && held == null && queued != null -> {
					toolCall("approve_train", """{"trainId":"$queued"}""")
				}

				else -> {
					null
				}
			}
		}

		val failure = runCatching { run.start() }.exceptionOrNull()

		checkNotNull(heldRef.get()) { "the scripted model found no valid hold" }
		assertThat(run.stampsOf(HighLevelCommand.HoldTrain::class.java).map { it.result }, name = "hold results")
			.isEqualTo(listOf(CommitResult.Held))
		assertThat(heldAtLastCycle.get(), name = "still held at the last cycle").isTrue()
		assertThat(generateSequence(failure) { it.cause }.any { it is DispatcherIdleException }, name = "end: $failure")
			.isTrue()
		assertThat(
			run.loop
				.latestDispatchLoopSnapshot()
				.snapshot.simTime,
			name = "no 180 s errorStop first"
		).isGreaterThan(IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS)
	}

	@Test
	fun `JSON-plan mode, one seeded request per cycle, three actions reach the drain, results in the next message`() {
		val ticks = CopyOnWriteArrayList<TickRecord>()
		val run = wire(jsonPlan = true, tickListener = { ticks += it })
		nextPlan = {
			val snapshot = run.loop.latestDispatchLoopSnapshot()
			val queued = snapshot.queuedTrains.firstOrNull()?.trainId
			val active = snapshot.snapshot.trainPerceptions.map { it.trainId }
			buildList {
				if (queued != null && active.size < 2) add(action("approve_train", "trainId" to queued))
				snapshot.snapshot.routes.forEach { add(action("renew_route", "route" to it.routeId)) }
				active.forEach { train ->
					run.nextHopTarget(train)?.let { add(action("set_route", "train" to train, "target" to it)) }
				}
			}.take(3)
		}

		run.start()

		val bodies = jsonPlanBodies.map { Json.parseToJsonElement(it).jsonObject }
		assertThat(bodies, name = "JSON-plan requests").isNotEmpty()
		bodies.forEach { body ->
			assertThat(body.containsKey("tools"), name = "tools").isEqualTo(false)
			assertThat(body["options"]!!.jsonObject["seed"]!!.jsonPrimitive.content, name = "seed").isEqualTo("$JSON_PLAN_SEED")
		}
		assertThat(bodies.size, name = "requests = inference cycles").isEqualTo(ticks.count { it.latencyMs != null })
		val drained = run.pipeline.stamps.stamps()
		val threeCommandPlan =
			jsonPlans.firstOrNull { plan ->
				val commands = plan.mapNotNull(::commandOf)
				commands.size == 3 && commands.all { command -> drained.any { it.parent == command } }
			}
		assertThat(threeCommandPlan != null, name = "a three-action answer whose three commands all reached the drain")
			.isTrue()
		checkNotNull(threeCommandPlan).mapNotNull(::commandOf).forEach { command ->
			drained.filter { it.parent == command }.forEach { stamp ->
				assertThat(stamp.command.author, name = "author").isEqualTo(ActionAuthor.LLM)
			}
		}
		run.outcomesPerParent().forEach { (id, count) -> assertThat(count, name = "outcomes of $id").isEqualTo(1) }
		val messages =
			bodies.map {
				it["messages"]!!
					.jsonArray
					.last()
					.jsonObject["content"]!!
					.jsonPrimitive.content
			}
		assertThat(
			messages.any { it.startsWith(JsonPlanDispatchAgent.RESULTS_HEADER) && it.contains("- renew_route(R") },
			name = "a cycle message led by the previous answer's results"
		).isTrue()
	}

	private fun action(
		name: String,
		vararg arguments: Pair<String, String>
	): JsonObject =
		JsonObject(mapOf("action" to JsonPrimitive(name)) + arguments.associate { it.first to JsonPrimitive(it.second) })

	/** The high-level command a JSON-plan action becomes, or `null` for `approve_train`. */
	private fun commandOf(action: JsonObject): HighLevelCommand? {
		fun arg(key: String) = action.getValue(key).jsonPrimitive.content
		return when (arg("action")) {
			"renew_route" -> HighLevelCommand.RenewRoute(arg("route"))
			"set_route" -> HighLevelCommand.SetRoute(arg("train"), arg("target"))
			else -> null
		}
	}

	/** One wired, not yet started V2 run. */
	private inner class V2Run(
		val loop: ShuntingLoop,
		val pipeline: RoutedPipeline,
		private val runtime: DispatcherRuntime,
		private val outcomes: List<AppliedOutcome>,
		private val inputs: V2ToolInputs,
		private val intrusion: Intrusion?,
		private val executor: OllamaSimpleExecutor,
		val execution: ArmCommandExecution?,
		val context: DefaultSimulationContext,
		private val runSimulation: () -> Unit
	) {
		/**
		 * The kernel's state of [train]'s holding now; only on the simulation thread. The cast instead of
		 * `RoutingServices.getExpiryDeadlineQuery()` is deliberate: the dedicated getter would fall back to
		 * `ExpiryDeadlineQuery.NONE` and read null deadlines quietly; this test must fail instead.
		 */
		fun heldState(train: String): Held {
			val registry = context.scope.get<PathReservationRegistry>()
			val expiry = context.getRoutingServices().getPathReservationService() as ExpiryDeadlineQuery
			val snapshot = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains).captureSnapshot()
			return Held(
				registry.heldRoutes(),
				snapshot.routes,
				registry.getPathInfo(train),
				snapshot.switches,
				snapshot.semaphores,
				expiry.expiresAt(train)
			)
		}

		fun start() {
			try {
				runWithDispatcher(runtime) { runSimulation() }
			} finally {
				executor.close()
			}
		}

		fun intruded(): Boolean = intrusion?.done == true

		/** The first `set_route` target the route table offers from where [train] can start now, or `null`. */
		fun nextHopTarget(train: String): String? = nextHopTargets(train).firstOrNull()

		/** Every `set_route` target the route table offers from where [train] can start now. */
		fun nextHopTargets(train: String): List<String> {
			val snapshot = inputs.snapshot()
			return inputs.routeTable.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.map { it.toName }
				.distinct()
				.filter {
					CommandTranslator.preCheck(
						snapshot,
						inputs.routeTable,
						HighLevelCommand.SetRoute(train, it)
					) == null
				}
		}

		/**
		 * The first `hold_train(train, forTrain, clearOf)` among the active trains that passes the translator's
		 * pre-check on the published snapshot, or `null`.
		 */
		fun validHold(forQueued: Boolean = false): HighLevelCommand.HoldTrain? {
			val snapshot = inputs.snapshot()
			val active = snapshot.snapshot.trainPerceptions.map { it.trainId }
			val others = if (forQueued) snapshot.queuedTrains.map { it.trainId } else active
			val points =
				inputs.routeTable.routes.values
					.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
					.flatMap { listOfNotNull(it.toName, it.stationTrackName) }
					.distinct()
			return active
				.flatMap { train -> others.filter { it != train }.map { train to it } }
				.flatMap { (train, forTrain) -> points.map { HighLevelCommand.HoldTrain(train, forTrain, it) } }
				.firstOrNull { CommandTranslator.preCheck(snapshot, inputs.routeTable, it) == null }
		}

		/** The stamps of the parents of [type], in drain order. */
		fun stampsOf(type: Class<*>) = pipeline.stamps.stamps().filter { type.isInstance(it.parent) }

		fun commandOutcomes(): List<AppliedOutcome.CommandOutcome> =
			outcomes.filterIsInstance<AppliedOutcome.CommandOutcome>()

		fun outcomesPerParent(): Map<Any, Int> =
			outcomes
				.filterIsInstance<AppliedOutcome.CommandOutcome>()
				.groupingBy<AppliedOutcome.CommandOutcome, Any> {
					it.id
				}.eachCount()
	}

	/**
	 * Reserves the first planned `set_route`'s route for another train through the kernel before the batch is posted,
	 * so its sections are held at D. It runs on the routing thread while the simulation thread is parked in
	 * [RoutedLockStep.step], which waits until the routing thread has posted the tool-emitted batch.
	 */
	private class Intrusion(
		private val separators: Map<String, DynamicPathSeparator>,
		private val service: PathReservationService
	) {
		@Volatile
		var done = false

		fun beforePost(batch: LowLevelBatch) {
			if (done) return
			val setRoute = batch.commands.filterIsInstance<LowLevelCommand.SetRoute>().firstOrNull() ?: return
			val from = checkNotNull(separators[setRoute.fromName]) { "no separator ${setRoute.fromName}" }
			val to = checkNotNull(separators[setRoute.toName]) { "no separator ${setRoute.toName}" }
			check(service.reservePath(INTRUDER, from, to) is PathReservationService.ReservationResult.Success) {
				"the intruder could not take ${setRoute.fromName} -> ${setRoute.toName}"
			}
			done = true
		}
	}

	private fun wire(
		intrude: Boolean = false,
		holds: Boolean = false,
		jsonPlan: Boolean = false,
		toolMode: ToolMode = ToolMode.INLINED_TOOL_CALLS,
		tickListener: PlannerTickListener? = null,
		afterRequestRoute: (train: String) -> Unit = {}
	): V2Run {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val lockStep = RoutedLockStep()
		val routeTable = buildRouteTable(context)
		val intrusion =
			if (intrude) {
				Intrusion(
					context.cellsOfType<DynamicRailSemaphore>().associateBy { it.name } +
						context.cellsOfType<DynamicInOut>().associateBy { it.name },
					context.getRoutingServices().getPathReservationService()
				)
			} else {
				null
			}
		val hooks =
			object : RoutingThreadHooks {
				override fun beforeTranslate(batch: HighLevelCycleBatch) = lockStep.hooks.beforeTranslate(batch)

				override fun beforePost(batch: LowLevelBatch) {
					intrusion?.beforePost(batch)
					lockStep.hooks.beforePost(batch)
				}

				override fun afterPost(batch: LowLevelBatch) = lockStep.hooks.afterPost(batch)
			}
		val pipeline = RoutedPipeline(loop::latestDispatchLoopSnapshot, routeTable, hooks = hooks)
		pipeline.closeRunsAtRunEnd(context)
		val inputs = V2ToolInputs(routeTable, loop::latestDispatchLoopSnapshot)
		val holder = SinkHolder()
		holder.current =
			EmittedActionSink { action ->
				if (action is DispatchAction.ApproveTrain) {
					pipeline.handOff.postAll(listOf(HighLevelCommand.ApproveTrain(action.trainId)), ActionAuthor.LLM)
				}
			}
		holder.commandSink = { pipeline.handOff.postCommands(listOf(it), ActionAuthor.LLM) }
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		val sensor = DefaultDispatchLoopSensorPort(loop::getLatestObservation)
		val tools = ToolGroupRegistry().assembleV2Tools(inputs, holder, perception, sensor)
		ToolSurface.assertExactly(tools, ToolSurface.V2)
		val endpoint = server.url("/").toString().trimEnd('/')
		val config = OllamaExecutorConfig(ollamaEndpoint = endpoint, maxAgentIterations = 20, toolMode = toolMode)
		val executor = OllamaSimpleExecutor(config)
		// Issue #1632: the JSON-plan mode's agent service where the tool-calling mode's builds a Koog agent.
		val service =
			if (jsonPlan) {
				JsonPlanAgentService(config, JSON_PLAN_SEED, holder.maxActionsPerTick)
			} else {
				DefaultAgentService(executor, config)
			}
		val agent =
			runBlocking {
				service.createDispatchAgent(
					modelName = config.modelName,
					tools = tools,
					systemPrompt = V2SystemPrompt.build(holder.maxActionsPerTick, loop.stationCapacity),
					messageParts = CycleMessageParts(PromptBudget(ToolSurface.V2))
				)
			}
		val factory = mockk<KoogAgentFactory>()
		coEvery { factory.createAgent(any()) } returns agent
		val oldQueue = DirectDecisionHandOff(CommandCorrelationMap())
		val adapter = KoogAgentPlanAdapter(factory, context, Duration.ofSeconds(20), CorrelationCycleCounter(), holder)
		tickListener?.let(adapter::addTickListener)
		val signal = DefaultSnapshotSignal()
		val driver =
			AgentLoopDriver(
				perceptionPort = perception,
				// Every action of this run is tool-emitted (approve_train through the holder's sink, the V2 tools
				// through its command sink), so the lock-step counts the hand-over from the holder's action count.
				planner = lockStep.planner(adapter, holder::actionsThisCycle),
				commandQueue = oldQueue,
				controller = NoOpSimulationController,
				dispatchLoopSensorPort = sensor,
				snapshotSignal = signal,
				isSimActive = { true },
				cycleHandOff = pipeline.handOff
			)
		val outcomes = CopyOnWriteArrayList<AppliedOutcome>()
		val actuator = observed(DefaultNetworkActuatorPort(env = context), afterRequestRoute)
		// Issue #1639: the hold tools need the arm's hold port, built as the production LLM arm builds it.
		val execution =
			if (holds) {
				loop.armCommandExecution(
					env = context,
					routeTable = routeTable,
					actuator = actuator,
					idleWatchdogStepArmed = false
				)
			} else {
				null
			}
		val applier =
			DispatchDecisionApplier(
				queue = oldQueue,
				networkActuator = actuator,
				onApproveTrain = { loop.approveQueuedTrain(it) },
				activeTrainCountProvider = { loop.getApprovedTrains().size },
				onApplyTimeCapacityRefusal = loop::recordCapacityRefusedEntry,
				maxConcurrentTrains = loop.stationCapacity,
				snapshotSource = loop::latestDispatchLoopSnapshot,
				routed = pipeline,
				routeTable = routeTable,
				outcomeSink = AppliedOutcomeSink { outcomes += it },
				commandExecution = execution
			)
		loop.controlStepListener =
			ControlStepListener {
				applier.onControlStep()
				lockStep.step(signal)
			}
		val runtime = DispatcherRuntime()
		runtime.install(routed = pipeline) {
			AgentDriverLoop(
				isActive = runtime::isActive,
				runCycle = { driver.runCycle().also { worked -> if (worked) lockStep.cycleDone() } }
			).run()
		}
		context.setMainProcess(loop)
		return V2Run(loop, pipeline, runtime, outcomes, inputs, intrusion, executor, execution, context) { context.run() }
	}

	/** [actuator], calling [after] behind every route request, on the simulation thread. */
	private fun observed(
		actuator: NetworkActuatorPort,
		after: (train: String) -> Unit
	): NetworkActuatorPort =
		object : NetworkActuatorPort by actuator {
			override fun requestRoute(
				trainName: String,
				fromEndpointName: String,
				toEndpointName: String
			): RouteRequestResult = actuator.requestRoute(trainName, fromEndpointName, toEndpointName).also { after(trainName) }

			override fun requestRoute(
				trainName: String,
				fromEndpointName: String,
				toEndpointName: String,
				recheck: RouteRecheck?
			): RouteRequestResult =
				actuator.requestRoute(trainName, fromEndpointName, toEndpointName, recheck).also { after(trainName) }
		}

	private companion object {
		fun codeOf(result: CommitResult): DenialCode? =
			when (result) {
				is CommitResult.Refused -> result.denial.code
				is CommitResult.RouteRequested -> (result.result as? RouteRequestResult.Denied)?.denial?.code
				else -> null
			}

		const val MODEL = "qwen2.5:7b-instruct"
		const val JSON_PLAN_SEED = 4711L
		const val END_TIME = 600L
		const val INTRUDER = "Intruder"
		val TOOL_RESULT = Regex("""Tool \w+ returned""")
	}
}
