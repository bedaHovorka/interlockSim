/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.EmergencyPoster
import cz.vutbr.fit.interlockSim.dispatcher.ResettingServerSocketFactory
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.DefaultAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationCapacity
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesSources
import cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan.JsonPlanAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.TimeoutNoOpCause
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedLockStep
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.closeRunsAtRunEnd
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.Train
import cz.vutbr.fit.interlockSim.sim.armCommandExecution
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * One `/api/chat` turn of the agent in a cycle (Issue #1630): the cycle's tick N, the cycle message (the user
 * message of the cycle's first turn), the turn's number in the cycle (0 for the first) and the last message of the
 * request (on a later turn, the inlined result of the previous tool call).
 */
open class ChatTurn(
	val tick: Long,
	val cycleMessage: String,
	val turnInCycle: Int,
	val requestBody: String,
	val lastContent: String
)

/** One recorded `/api/chat` exchange of a cycle: the turn, the reply body and the wall time the model took. */
class ChatExchange(
	val turn: ChatTurn,
	val replyBody: String,
	val wallNanos: Long = 0L
)

/** Answers the agent's model requests in a [V2TrialRun]. */
interface ModelBackend {
	/** The reply body to the `/api/chat` [turn]. */
	fun chat(turn: ChatTurn): String

	/** The reply body to any other request of [path] (the model warm-up). */
	fun other(
		path: String,
		body: String
	): String = "{}"
}

/**
 * The V2 cycle of `cervenyUjezd` on the production agent path, for the trial corpus and runner of Issue #1630 (SP11.4):
 * the real [KoogAgentFactory] with the default model profile and the prompt variant set to V2 (R47), the V2 tools of
 * [ToolGroupRegistry.assembleV2Tools] with the arm's hold port and emergency channel, the routing hand-off, the
 * routing thread and the routed drain of a `shuntingLoop` run on `cerveny_ujezd.xml` (generator seed 0, the
 * historical one), paced by [RoutedLockStep]. The model is a [MockWebServer] whose [ModelBackend] answers each
 * `/api/chat` turn: a script, a recorded reply, or a live Ollama behind it.
 *
 * Under the lock-step each cycle reads tick N and its batch is drained at D = N + 1, so a script makes the run, and
 * every cycle message, deterministic; the run names its trains from `Train #1` ([restartTrainNumbering]), and a
 * message is compared in its [CanonicalTrainNames] form.
 *
 * The engine-liveness watchdog is off in the run ([disarmEngineLiveness], Issue #1828): the lock-step's wait bound is
 * what ends a cycle that does not answer.
 *
 * The creator closes the run (`use`): [close] ends what a run that never started still holds and closes the context,
 * so a finished trial releases its context and its whole run (Issue #1807); a construction that fails releases what
 * it already made the same way. The first `OutOfMemoryError` of a cycle, a model call or the simulation — also when
 * its cause chain carries it as a suppressed exception — is recorded and [start] throws it as one, naming the tick
 * and the thread; one on a thread of the JDK's HTTP client can still look like a timeout.
 *
 * @param endTime the simulated end of the run in seconds
 * @param backend the model
 * @param waitBoundSeconds the lock-step's wait bound; a live model's cycle must fit in it
 * @param toolMode the transport of the tool results (Issue #1638); in both modes each result's text starts with
 *   [TOOL_RESULT] and the results of one reply's calls follow its assistant message in the next turn's request, in
 *   call order: inlined, as parts of one user message; native, as one `role=tool` message each, after an empty user
 *   message ([toolResultsOfRequest] reads both)
 * @param track registers the run's context for cleanup (a test's `tracked()`)
 * @param profile the model profile of the agent (Issue #1631: the cell's profile); the default profile on V2 in
 *   [toolMode] by default
 * @param network the network and traffic (Issue #1631: the Praha low-traffic corpus beside Červený Újezd)
 * @param jsonPlanFrom on a `JSON_PLAN` [profile], the first tick the JSON-plan agent answers; the cycles before it run
 *   the inlined tool-calling agent, so a script rebuilds the corpus state exactly as in the tool-calling mode. `null`
 *   answers every cycle in the JSON-plan mode.
 * @param samplingSeed the sampling seed of the JSON-plan requests
 * @param trafficSeed the generator seed of the network's traffic (`CorpusEntry.seed`)
 */
class V2TrialRun(
	endTime: Long,
	private val backend: ModelBackend,
	waitBoundSeconds: Long = SCRIPTED_WAIT_BOUND_SECONDS,
	toolMode: ToolMode = ToolMode.INLINED_TOOL_CALLS,
	track: (DefaultSimulationContext) -> DefaultSimulationContext = { it },
	val profile: DispatcherModelProfile = defaultProfileOnV2().copy(toolMode = toolMode),
	network: TrialNetwork = TrialNetwork.CERVENY_UJEZD,
	jsonPlanFrom: Long? = null,
	samplingSeed: Long = DEFAULT_SAMPLING_SEED,
	trafficSeed: Long = 0L
) : AutoCloseable {
	private val server = MockWebServer().apply { serverSocketFactory = ResettingServerSocketFactory }

	/**
	 * The model calls run here, off the model server's threads: a call still in flight when the run ends (a live
	 * Ollama reply the agent stopped waiting for) is cancelled at [start]'s end, so the server's shutdown never
	 * waits on it.
	 */
	private val modelCalls =
		Executors.newCachedThreadPool { Thread(it, "v2-trial-model-call").apply { isDaemon = true } }
	private val callsInFlight: MutableSet<Future<String>> = ConcurrentHashMap.newKeySet()
	val loop: ShuntingLoop
	val pipeline: RoutedPipeline
	val routeTable: RouteTable
	val execution: ArmCommandExecution
	val inputs: V2ToolInputs

	/** Every recorded `/api/chat` exchange, in order. */
	val exchanges: MutableList<ChatExchange> = CopyOnWriteArrayList()

	/** The ticks whose first cycle ended with a failure, for example at the agent's iteration cap (Issue #1830). */
	val failedCycles: Set<Long> get() = cycleFailures.filterValues { it }.keys

	private val cycleFailures = ConcurrentHashMap<Long, Boolean>()

	/** Every published outcome with the tick it was published at. */
	val outcomes: MutableList<Pair<Long, AppliedOutcome>> = CopyOnWriteArrayList()

	/** Called at the first turn of every cycle, on the model server's thread, with the cycle's tick and message. */
	@Volatile
	var onCycle: (Long, String) -> Unit = { _, _ -> }

	/** The simulation context the trial runs on; assigned first in the init's guarded wiring. */
	private val context: DefaultSimulationContext

	private val runtime = DispatcherRuntime()

	/**
	 * The executor and the plan adapter, nullable until the wiring reaches them (Issue #1807): a construction that
	 * fails releases what it already made, and `release` must not touch a part the wiring never reached.
	 */
	private var executor: OllamaSimpleExecutor? = null

	/** The run's plan adapter: its cached agent is released at the run end ([start]), as production does. */
	private var adapter: KoogAgentPlanAdapter? = null

	@Volatile
	private var cycleMessage = ""

	@Volatile
	private var turnInCycle = 0

	@Volatile
	private var cycleTick = 0L

	private var released = false

	/** The first `OutOfMemoryError` with the tick and thread it was seen at: one publication, complete record. */
	private val firstOutOfMemory = AtomicReference<RunOutOfMemory?>()

	init {
		// A construction that fails releases what it already made (Issue #1807): the live callers no longer pass
		// `tracked()`, so a context, a model server or an executor the wiring left behind would leak into the
		// harness's retries with nothing to find them. [created] is the context to close; once [context] is set,
		// it is the same object.
		var created: DefaultSimulationContext? = null
		try {
			created = network.newContext()
			restartTrainNumbering()
			server.dispatcher = Dispatch()
			server.start()
			context = track(created)
			disarmEngineLiveness()
			context.getInOuts()
			loop = network.loop(context, endTime, trafficSeed)
			val lockStep = RoutedLockStep(waitBoundSeconds = waitBoundSeconds)
			routeTable = buildRouteTable(context)
			pipeline = RoutedPipeline(loop::latestDispatchLoopSnapshot, routeTable, hooks = lockStep.hooks)
			pipeline.closeRunsAtRunEnd(context)
			val actuator = DefaultNetworkActuatorPort(env = context)
			execution =
				loop.armCommandExecution(
					env = context,
					routeTable = routeTable,
					actuator = actuator,
					idleWatchdogStepArmed = false
				)
			val poster = EmergencyPoster(execution.emergencyQueue)
			inputs = V2ToolInputs(routeTable, loop::latestDispatchLoopSnapshot) { poster }
			val holder = SinkHolder(maxActionsPerTick = profile.maxActionsPerTick)
			val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
			loop.snapshotCaptureHook = perception::captureSnapshot
			val sensor = DefaultDispatchLoopSensorPort(loop::getLatestObservation)
			val config =
				OllamaExecutorConfig(ollamaEndpoint = server.url("/").toString().trimEnd('/')).forProfile(profile)
			val toolCallingConfig =
				if (profile.toolMode == ToolMode.JSON_PLAN) config.copy(toolMode = ToolMode.INLINED_TOOL_CALLS) else config
			val executorValue = OllamaSimpleExecutor(toolCallingConfig)
			executor = executorValue
			val toolCalling = DefaultAgentService(executorValue, toolCallingConfig)
			val agentService =
				if (profile.toolMode == ToolMode.JSON_PLAN) {
					TickSwitchingAgentService(
						before = toolCalling,
						from = JsonPlanAgentService(config, samplingSeed, profile.maxActionsPerTick),
						fromTick = jsonPlanFrom ?: Long.MIN_VALUE,
						tick = { loop.latestDispatchLoopSnapshot().tick }
					)
				} else {
					toolCalling
				}
			val oldQueue = DirectDecisionHandOff(CommandCorrelationMap())
			val channel = AppliedOutcomeChannel()
			val factory =
				KoogAgentFactory(
					toolRegistry = ToolGroupRegistry(),
					ollamaConfig = config,
					agentService = agentService,
					perceptionPort = perception,
					dispatchLoopSensorPort = sensor,
					sinkHolder = holder,
					emissionPoster = pipeline.handOff,
					outcomeFeed = channel,
					promptVariant = profile.promptVariant,
					stationCapacityProvider = { StationCapacity(loop.stationCapacity) },
					v2InputsProvider = { inputs },
					promptTokenFactor = profile.promptTokenFactor,
					routeWarningLeadSimSeconds = YourRoutesSources.warningLeadOf(profile)
				)
			factory.checkWiring(context)
			val adapterValue =
				KoogAgentPlanAdapter(
					factory,
					context,
					Duration.ofSeconds(profile.inferenceTimeoutSeconds),
					CorrelationCycleCounter(),
					holder
				)
			adapter = adapterValue
			// The driver reports a cycle while the lock-step still holds the simulation at the cycle's tick.
			adapterValue.addTickListener { noteCycle(cycleFailures, loop.latestDispatchLoopSnapshot().tick, it) }
			val signal = DefaultSnapshotSignal()
			val driver =
				AgentLoopDriver(
					perceptionPort = perception,
					planner = lockStep.planner(adapterValue),
					commandQueue = oldQueue,
					controller = NoOpSimulationController,
					dispatchLoopSensorPort = sensor,
					snapshotSignal = signal,
					isSimActive = { true },
					cycleHandOff = pipeline.handOff,
					// Issue #1833: as production wires the V2 LLM arm.
					settledPicture = pipeline.current.settledPicture
				)
			val sink =
				AppliedOutcomeSink {
					channel.publish(it)
					outcomes += loop.latestDispatchLoopSnapshot().tick to it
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
					outcomeSink = sink,
					commandExecution = execution
				)
			loop.controlStepListener =
				ControlStepListener {
					applier.onControlStep()
					// Issue #1833: the driver refuses an observation that does not show its last cycle; releasing it for
					// one would wait for a cycle that never comes.
					if (pipeline.current.settledPicture.permits(loop.getLatestObservation().tick)) lockStep.step(signal)
					awaitRoutingSettled(waitBoundSeconds)
				}
			runtime.install(routed = pipeline) {
				AgentDriverLoop(
					isActive = runtime::isActive,
					runCycle = { noting { driver.runCycle().also { worked -> if (worked) lockStep.cycleDone() } } }
				).run()
			}
			context.setMainProcess(loop)
		} catch (t: Throwable) {
			// [created] is the context to close: when the wiring threw before `track` returned, [context] is
			// unassigned and must not be read; when the wiring threw later, it is the same object.
			created?.close()
			release()
			throw t
		}
	}

	/**
	 * Switches the engine-liveness watchdog off for this run (Issue #1828) and keeps every other harness setting. The
	 * lock-step blocks simulated time while the model answers, so the watchdog's budget (120 s of wall time plus 0.05 s
	 * per simulated second) would end a long run of a slow model as `ENGINE_STALLED`; the lock-step's wait bound
	 * already ends a cycle that never answers.
	 */
	private fun disarmEngineLiveness() {
		val settings = context.runHarnessSettings
		context.runHarnessSettings = settings.copy(watchdog = settings.watchdog.copy(engineLiveness = false))
	}

	/**
	 * Waits until every batch handed over was settled by the routing thread (posted, or refused whole). The LLM arm's
	 * planner returns no decisions (the tools post as a side effect), so [RoutedLockStep] counts no handed batch for
	 * it; without this wait a batch could reach the queue after the next drain, and the run would depend on timing.
	 */
	private fun awaitRoutingSettled(waitBoundSeconds: Long) {
		val deadline = System.nanoTime() + waitBoundSeconds * NANOS_PER_SECOND
		while (pipeline.routingThread.undrainedCycles() > pipeline.queue.pendingBatches()) {
			check(System.nanoTime() < deadline) { "The routing thread did not settle a batch in $waitBoundSeconds s" }
			Thread.sleep(1)
		}
	}

	/** The latest published snapshot (on the model server's thread inside a cycle: the cycle's own, tick N). */
	fun snapshot(): DispatchLoopSnapshot = loop.latestDispatchLoopSnapshot()

	/** The active trains the hold port holds now (inside a cycle the simulation thread is parked, see the class KDoc). */
	fun heldTrains(): Set<String> =
		snapshot()
			.snapshot.trainPerceptions
			.map { it.trainId }
			.filter { execution.holdPort.isHeld(it) }
			.toSet()

	/**
	 * Runs the simulation to its end; the failure that ended it, if any, is returned, not thrown. Once the dispatcher
	 * has stopped, the adapter's cached agent is released before the shared executor closes, so no agent leaks.
	 *
	 * @throws OutOfMemoryError when the run ran out of memory: it is not a result, whatever the run reached
	 */
	fun start(): Throwable? {
		val failure =
			try {
				runCatching { runWithDispatcher(runtime) { context.run() } }.exceptionOrNull()
			} finally {
				release()
			}
		outOfMemoryIn(failure)?.let(::note)
		firstOutOfMemory.get()?.let {
			throw OutOfMemoryError(
				"OutOfMemoryError in the V2 trial run at tick ${it.tick} on thread ${it.thread}: ${it.error.message}"
			).initCause(it.error)
		}
		return failure
	}

	override fun close() {
		release()
		context.close()
	}

	/** Stops the model calls, the agent, the executor and the model server; once. */
	private fun release() {
		if (released) return
		released = true
		adapter?.releaseAgent()
		executor?.close()
		modelCalls.shutdownNow()
		callsInFlight.forEach { it.cancel(true) }
		server.shutdown()
	}

	/** The first `OutOfMemoryError` of a run and where it was seen; one instance, so `note` publishes it complete. */
	private class RunOutOfMemory(
		val error: OutOfMemoryError,
		val tick: Long,
		val thread: String
	)

	/** Records the first `OutOfMemoryError`; allocates nothing but its record. */
	private fun note(error: OutOfMemoryError) {
		firstOutOfMemory.compareAndSet(null, RunOutOfMemory(error, cycleTick, Thread.currentThread().name))
	}

	private inline fun <T> noting(block: () -> T): T =
		try {
			block()
		} catch (e: OutOfMemoryError) {
			note(e)
			throw e
		}

	/**
	 * Runs one model call on [modelCalls]; `null` when the run ended before it answered (the caller is gone, the
	 * server answers 503). A failure of the call itself is rethrown as before.
	 */
	private fun modelCall(call: () -> String): String? {
		val future =
			try {
				modelCalls.submit(Callable { noting(call) })
			} catch (_: RejectedExecutionException) {
				return null
			}
		callsInFlight += future
		return try {
			if (modelCalls.isShutdown) future.cancel(true)
			future.get()
		} catch (_: CancellationException) {
			null
		} catch (e: ExecutionException) {
			if (e.cause is InterruptedException) null else throw e.cause ?: e
		} finally {
			callsInFlight -= future
		}
	}

	private inner class Dispatch : MockDispatcher() {
		override fun dispatch(request: RecordedRequest): MockResponse =
			try {
				noting { answer(request) }
			} catch (_: OutOfMemoryError) {
				unavailable()
			}

		private fun answer(request: RecordedRequest): MockResponse {
			val body = request.body.readUtf8()
			val path = request.path.orEmpty()
			if (path != CHAT_PATH) return modelCall { backend.other(path, body) }?.let(::json) ?: unavailable()
			val last = lastContent(body)
			// A JSON-plan request (Issue #1632, `format` set) is a whole cycle, led by the previous answer's results.
			val newCycle = FORMAT_KEY in body || (CYCLE_MARK in last && !TOOL_RESULT.containsMatchIn(last))
			if (newCycle) {
				cycleMessage = last
				turnInCycle = 0
				cycleTick = snapshot().tick
				onCycle(cycleTick, last)
			} else {
				turnInCycle++
			}
			// The cycle's own tick for every turn of it (Issue #1631): a later turn must not read a snapshot the
			// simulation published after the cycle began, or a scripted cycle's turns would be routed to the model.
			val turn = ChatTurn(cycleTick, cycleMessage, turnInCycle, body, last)
			val started = System.nanoTime()
			val reply = modelCall { backend.chat(turn) } ?: return unavailable()
			exchanges += ChatExchange(turn, reply, System.nanoTime() - started)
			return json(reply)
		}
	}

	companion object {
		/**
		 * Puts into [failures] whether the first cycle of [tick] failed, from its [record]. A record without a latency
		 * is skipped: no inference ran (an open circuit breaker), so a later cycle of the tick is the judged one.
		 */
		fun noteCycle(
			failures: MutableMap<Long, Boolean>,
			tick: Long,
			record: TickRecord
		) {
			if (record.latencyMs != null) failures.putIfAbsent(tick, failed(record))
		}

		/**
		 * Whether [record]'s cycle ended with a failure. A cycle the model ended without a call did not. A cut reply
		 * (`THINKING_TRUNCATED`) does not count either: it can be followed by a complete reply whose call is dropped,
		 * and that loss must stay visible.
		 */
		private fun failed(record: TickRecord): Boolean {
			val afterEmission = record.failedAfterEmissionCause
			val noOp = record.timeoutNoOpCause
			return (afterEmission != null && afterEmission != SilentCycleCause.THINKING_TRUNCATED) ||
				record.outcome == TickOutcome.LLM_EXCEPTION ||
				(
					noOp != null &&
						noOp != TimeoutNoOpCause.NO_TOOL_CALL &&
						noOp != TimeoutNoOpCause.THINKING_TRUNCATED
				)
		}

		/** The lock-step bound of a scripted run. */
		const val SCRIPTED_WAIT_BOUND_SECONDS: Long = 30L

		private const val NANOS_PER_SECOND = 1_000_000_000L

		/** The most `Throwable`s [outOfMemoryIn] walks, so the search stays bounded. */
		private const val MAX_THROWS_TO_SCAN = 64

		/**
		 * The `OutOfMemoryError` among [failure]'s causes and suppressed exceptions, or `null`. The run end can wrap
		 * the simulation failure in a teardown failure ([DefaultSimulationContext.endRun] throws the teardown's
		 * `Throwable` with the run failure suppressed), so the suppressed chain carries it too. The walk is depth
		 * first along the causes, suppressed exceptions follow, and a `Throwable` is visited once, so a suppression
		 * cycle cannot loop it.
		 */
		fun outOfMemoryIn(failure: Throwable?): OutOfMemoryError? {
			val seen = HashSet<Throwable>()
			val queue = ArrayDeque<Throwable>()
			failure?.let(queue::addLast)
			var scanned = 0
			while (queue.isNotEmpty() && scanned < MAX_THROWS_TO_SCAN) {
				val current = queue.removeFirst()
				if (!seen.add(current)) continue
				scanned++
				if (current is OutOfMemoryError) return current
				current.cause?.let(queue::addFirst)
				current.suppressed.forEach(queue::addLast)
			}
			return null
		}

		/** The model profile of the V2 check (R47): the default profile, only the prompt variant set to V2. */
		const val PROFILE_ID: String = "qwen25-7b-instruct"

		const val CHAT_PATH: String = "/api/chat"

		/** The sampling seed of a JSON-plan trial when none is named (`DispatcherRunConfig`'s default). */
		const val DEFAULT_SAMPLING_SEED: Long = 42L

		private const val FORMAT_KEY = "\"format\""
		const val CYCLE_MARK: String = "Dispatch cycle at simTime="
		val TOOL_RESULT: Regex = Regex("""^Tool \w+ returned""")

		/**
		 * Names the run's trains from `Train #1` again, as a fresh JVM does. Train names come from a process-wide
		 * counter (`Train.countValue`) that production never resets, and a name's digits change the text the model
		 * reads: an echoed argument or a detail is cut by tokens, and every digit is a token. Without this, a rebuilt
		 * message would depend on how many trains the JVM made before (measured: a cut `Train #1…` in a detail).
		 * Test-only; the runs of one JVM are sequential and none is live when the next starts.
		 */
		fun restartTrainNumbering() {
			Train::class.java
				.getDeclaredField("countValue")
				.apply { isAccessible = true }
				.setInt(null, 0)
		}

		/** [PROFILE_ID] with the prompt variant V2. */
		fun defaultProfileOnV2(): DispatcherModelProfile =
			checkNotNull(DispatcherModelProfiles.shipped.byId(PROFILE_ID)) { "No shipped profile $PROFILE_ID" }
				.copy(promptVariant = PromptVariant.V2)

		/** The content of the last message of an `/api/chat` request body. */
		fun lastContent(body: String): String =
			Json
				.parseToJsonElement(body)
				.jsonObject["messages"]
				?.jsonArray
				?.lastOrNull()
				?.jsonObject
				?.get("content")
				?.jsonPrimitive
				?.content
				.orEmpty()

		/**
		 * The tool results [lastContent] (the last message of a request) carries, in call order: the agent inlines the
		 * results of one reply's calls as one message, one `Tool <name> returned…` part per call
		 * (`ToolResultInliningPromptExecutor`). Empty when it is no tool result.
		 */
		fun toolResultsOf(lastContent: String): List<String> =
			if (!TOOL_RESULT.containsMatchIn(lastContent)) {
				emptyList()
			} else {
				lastContent.split(RESULT_START).filter { it.isNotBlank() }.map { it.trimEnd('\n') }
			}

		/**
		 * The tool results of an `/api/chat` request [body], in call order, whatever the tool mode: the contents of the
		 * `role=tool` messages after the last assistant message (native: Koog's Ollama DTO has no `tool_call_id`, so the
		 * results match the calls by position), or else the inlined parts of the last message ([toolResultsOf]).
		 */
		fun toolResultsOfRequest(body: String): List<String> {
			val messages =
				Json
					.parseToJsonElement(body)
					.jsonObject["messages"]
					?.jsonArray
					.orEmpty()
					.map { it.jsonObject }
			val roleOf = { message: JsonObject -> message["role"]?.jsonPrimitive?.content }
			val toolMessages =
				messages
					.drop(messages.indexOfLast { roleOf(it) == "assistant" } + 1)
					.filter { roleOf(it) == "tool" }
			return if (toolMessages.isEmpty()) {
				toolResultsOf(lastContent(body))
			} else {
				toolMessages.map { it["content"]?.jsonPrimitive?.content.orEmpty() }
			}
		}

		private val RESULT_START = Regex("""\n(?=Tool \w+ returned)""")

		/**
		 * Whether [replyBody] is a real text end of a cycle (Issue #1631 L3): it parses, has no `tool_calls`, a non-blank
		 * `message.content`, and `done_reason == "stop"`.
		 */
		fun isTextEnd(replyBody: String): Boolean =
			runCatching {
				val reply = Json.parseToJsonElement(replyBody).jsonObject
				val message = reply["message"]?.jsonObject ?: return@runCatching false
				val calls = (message["tool_calls"] as? JsonArray).orEmpty()
				val content = (message["content"] as? JsonPrimitive)?.contentOrNull
				calls.isEmpty() && !content.isNullOrBlank() && (reply["done_reason"] as? JsonPrimitive)?.contentOrNull == "stop"
			}.getOrDefault(false)

		/**
		 * Whether [replyBody] has a `message.content` that is not empty (a blank one counts, as it does for Koog). Ollama
		 * sends `message.content` as a string; a reply with an array-valued content would read as empty here.
		 */
		fun hasContent(replyBody: String): Boolean =
			runCatching {
				val message = Json.parseToJsonElement(replyBody).jsonObject["message"]?.jsonObject
				!(message?.get("content") as? JsonPrimitive)?.contentOrNull.isNullOrEmpty()
			}.getOrDefault(false)

		/** The tool calls of a reply body, in order: name and arguments. */
		fun toolCallsOf(replyBody: String): List<Pair<String, JsonObject>> =
			runCatching {
				Json
					.parseToJsonElement(replyBody)
					.jsonObject["message"]
					?.jsonObject
					?.get("tool_calls")
					?.jsonArray
					.orEmpty()
					.map {
						val function = it.jsonObject.getValue("function").jsonObject
						val arguments = function["arguments"]
						function.getValue("name").jsonPrimitive.content to
							(
								arguments as? JsonObject
									?: runCatching { Json.parseToJsonElement(arguments!!.jsonPrimitive.content).jsonObject }
										.getOrDefault(JsonObject(emptyMap()))
							)
					}
			}.getOrDefault(emptyList())

		private fun unavailable(): MockResponse = MockResponse().setResponseCode(HTTP_UNAVAILABLE)

		private const val HTTP_UNAVAILABLE = 503

		private fun json(body: String): MockResponse =
			MockResponse().setResponseCode(200).setBody(body).setHeader("Content-Type", "application/json")
	}
}
