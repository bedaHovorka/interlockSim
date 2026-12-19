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
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.agents.DefaultAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.EmittedActionSink
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.agents.V2SystemPrompt
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
 */
class V2ToolsWiredRunCiTest : DispatcherKoinTestBase() {
	private lateinit var server: MockWebServer
	private val toolCallIds = AtomicInteger()

	/** Supplies the scripted model's next tool call from the run's live state; set per test. */
	@Volatile
	private var nextCall: () -> String? = { null }

	@BeforeEach
	fun startServer() {
		server = MockWebServer()
		server.dispatcher =
			object : MockDispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse {
					if (request.path != "/api/chat") return json("{}")
					val body = request.body.readUtf8()
					// The turn after a tool result (inlined as "Tool x returned", ToolResultInliningPromptExecutor) ends
					// the cycle with plain text; the cycle's first turn gets one call.
					val call = if (TOOL_RESULT.containsMatchIn(lastContent(body).orEmpty())) null else nextCall()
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
		arguments: String
	): String =
		chat(
			"""{"role":"assistant","content":"","tool_calls":[{"id":"c${toolCallIds.incrementAndGet()}",""" +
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
				active == null && queued != null -> toolCall("approve_train", """{"trainId":"$queued"}""")
				routes.isNotEmpty() && !drained(HighLevelCommand.RenewRoute::class.java) ->
					toolCall("renew_route", """{"route":"${routes.first().routeId}"}""")
				unentered != null && !drained(HighLevelCommand.CancelRoute::class.java) ->
					toolCall("cancel_route", """{"route":"${unentered.routeId}"}""")
				active != null && hop != null -> toolCall("set_route", """{"train":"$active","target":"$hop"}""")
				else -> null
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
				active == null && queued != null -> toolCall("approve_train", """{"trainId":"$queued"}""")
				active != null && hop != null && !run.intruded() ->
					toolCall("set_route", """{"train":"$active","target":"$hop"}""")
				else -> null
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

	/** One wired, not yet started V2 run. */
	private inner class V2Run(
		val loop: ShuntingLoop,
		val pipeline: RoutedPipeline,
		private val runtime: DispatcherRuntime,
		private val outcomes: List<AppliedOutcome>,
		private val inputs: V2ToolInputs,
		private val intrusion: Intrusion?,
		private val executor: OllamaSimpleExecutor,
		private val runSimulation: () -> Unit
	) {
		fun start() {
			try {
				runWithDispatcher(runtime) { runSimulation() }
			} finally {
				executor.close()
			}
		}

		fun intruded(): Boolean = intrusion?.done == true

		/** The first `set_route` target the route table offers from where [train] can start now, or `null`. */
		fun nextHopTarget(train: String): String? {
			val snapshot = inputs.snapshot()
			return inputs.routeTable.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.map { it.toName }
				.distinct()
				.firstOrNull {
					CommandTranslator.preCheck(
						snapshot,
						inputs.routeTable,
						HighLevelCommand.SetRoute(train, it)
					) == null
				}
		}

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

	private fun wire(intrude: Boolean = false): V2Run {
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
					pipeline.handOff.postAll(listOf(DispatchDecision.ApproveTrain(action.trainId)), ActionAuthor.LLM)
				}
			}
		holder.commandSink = { pipeline.handOff.postCommands(listOf(it), ActionAuthor.LLM) }
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		val sensor = DefaultDispatchLoopSensorPort(loop::getLatestObservation)
		val tools = ToolGroupRegistry().assembleV2Tools(inputs, holder, perception, sensor)
		ToolSurface.assertExactly(tools, ToolSurface.V2)
		val config = OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/'), maxAgentIterations = 20)
		val executor = OllamaSimpleExecutor(config)
		val agent =
			runBlocking {
				DefaultAgentService(executor, config).createDispatchAgent(
					modelName = config.modelName,
					tools = tools,
					systemPrompt = V2SystemPrompt.build(holder.maxActionsPerTick, loop.stationCapacity),
					toolSurface = ToolSurface.V2
				)
			}
		val factory = mockk<KoogAgentFactory>()
		coEvery { factory.createAgent(any()) } returns agent
		val oldQueue = ActuatorCommandQueue(correlationMap = CommandCorrelationMap())
		val adapter = KoogAgentPlanAdapter(factory, context, Duration.ofSeconds(20), oldQueue, holder)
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
		val applier =
			DispatchDecisionApplier(
				queue = oldQueue,
				networkActuator = DefaultNetworkActuatorPort(env = context),
				onApproveTrain = { loop.approveQueuedTrain(it) },
				activeTrainCountProvider = { loop.getApprovedTrains().size },
				maxConcurrentTrains = loop.stationCapacity,
				snapshotSource = loop::latestDispatchLoopSnapshot,
				routed = pipeline,
				routeTable = routeTable,
				outcomeSink = AppliedOutcomeSink { outcomes += it }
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
		return V2Run(loop, pipeline, runtime, outcomes, inputs, intrusion, executor) { context.run() }
	}

	private companion object {
		fun codeOf(result: CommitResult): DenialCode? =
			when (result) {
				is CommitResult.Refused -> result.denial.code
				is CommitResult.RouteRequested -> (result.result as? RouteRequestResult.Denied)?.denial?.code
				else -> null
			}

		const val MODEL = "qwen2.5:7b-instruct"
		const val END_TIME = 600L
		const val INTRUDER = "Intruder"
		val TOOL_RESULT = Regex("""Tool \w+ returned""")
	}
}
