/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.di

import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoopHolder
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.ContextSlots
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DelegatingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.AgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.DefaultAgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.PreparedEntryJourney
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationCapacity
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesSources
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservationProjector
import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservationSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeAggregator
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionListenerHub
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import org.koin.core.module.Module
import org.koin.core.module.dsl.onClose
import org.koin.core.module.dsl.withOptions
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import org.koin.dsl.module
import java.nio.file.Path
import java.util.UUID

/**
 * Resolves the [DefaultSimulationContext] this scope was opened for.
 *
 * All `scoped<...>` bindings below need the live context that backs their
 * [DefaultSimulationContext]-scoped Koin scope; this is the single place that resolves it and
 * throws consistently if the scope was somehow opened without one.
 */
private fun Scope.requireContextSource(): DefaultSimulationContext =
	getSource<DefaultSimulationContext>()
		?: throw IllegalStateException("DefaultSimulationContext source not found in scope")

/**
 * Builds the [RunParameters] recorded for a rule-based-arm run from [runConfig].
 *
 * Extracted to a standalone, non-Koin function so tests can exercise the exact mapping the
 * `scoped<DispatcherRunRecorder>` binding below uses — including a non-default
 * [DispatcherRunConfig.inferenceTimeoutSeconds] read from an injected property lookup — without
 * needing a live Koin scope. Constructing a [DispatcherRunConfig] never needs Koin at all.
 *
 * `temperature`/`model`/`promptVariant` stay at their "no prompt" values (`0.0`/`""`/`""`)
 * because a rule-based run has no prompt at all — see [RunParameters.model]'s and
 * [RunParameters.promptVariant]'s own KDoc for why the report's "rule-based" label depends on
 * exactly these sentinels rather than the LLM-arm defaults. The circuit-breaker knobs are copied
 * from [runConfig] exactly like [DispatcherRunConfig.inferenceTimeoutSeconds]: a rule-based run
 * never contacts the LLM so its breaker never engages, but the run JSON still records the
 * configuration the run held (Issue #1058), keeping aborted and completed runs of the same cell
 * in one report group.
 *
 * @since Issue #834 (SP2c.11 — inferenceTimeoutSeconds/promptVariant threading);
 *   circuit-breaker knobs copied in Issue #1058
 */
internal fun ruleBasedRunParameters(runConfig: DispatcherRunConfig): RunParameters =
	RunParameters(
		tickPeriodMs = runConfig.tickPeriodMs,
		historyN = runConfig.historyN,
		temperature = 0.0,
		maxActionsPerTick = runConfig.maxActionsPerTick,
		model = "",
		seed = null,
		inferenceTimeoutSeconds = runConfig.inferenceTimeoutSeconds,
		promptVariant = "",
		circuitBreakerFailureThreshold = runConfig.circuitBreakerFailureThreshold,
		circuitBreakerCooldownSeconds = runConfig.circuitBreakerCooldownSeconds
	)

/**
 * Koin DI module for `:dispatcher-agent`'s components: the rule-based/LLM dispatcher, the Ollama
 * executor and tool registry, and the per-simulation sensor/actuator ports and agent factory.
 *
 * ## Bindings provided
 *
 * | Component | Scope | Default |
 * |---|---|---|
 * | [Dispatcher] | factory, takes a [StationCapacity] | [RuleBasedDispatcher] |
 * | [DispatcherPlanner] | factory, takes a [StationCapacity] | [RuleBasedPlanAdapter] |
 * | [AgentService] | singleton | [DefaultAgentService] |
 * | [DispatcherRunConfig] | singleton | [DispatcherRunConfig.fromProperties] |
 * | [DispatcherModelProfile] | singleton | [DispatcherModelProfiles.resolve] |
 * | [OllamaExecutorConfig] | singleton | [OllamaExecutorConfig.default] for the profile |
 * | [OllamaSimpleExecutor] | singleton | [OllamaSimpleExecutor] |
 * | [ModelfileHashSource] | singleton | [OllamaModelfileHashSource] |
 * | [ToolGroupRegistry] | singleton | [ToolGroupRegistry] |
 * | [NetworkPerceptionPort] | per [DefaultSimulationContext] | [DefaultNetworkPerceptionPort] |
 * | [NetworkActuatorPort] | per [DefaultSimulationContext] | [DefaultNetworkActuatorPort] |
 * | [CommandCorrelationMap] | per [DefaultSimulationContext] | new instance |
 * | [CorrelationCycleCounter] | per [DefaultSimulationContext] | the [DispatcherRuntime]'s |
 * | [ActuatorCommandQueue] | per [DefaultSimulationContext] | new instance |
 * | [AppliedOutcomeChannel] | per [DefaultSimulationContext] | new instance |
 * | [ActionOutcomeAggregator] | per [DefaultSimulationContext] | new instance |
 * | [DispatchLoopSensorPort] | per [DefaultSimulationContext] | [MainProcessDispatchLoopSensorPort] |
 * | [DispatcherObservationSource] | per [DefaultSimulationContext] | [DispatcherObservationProjector] |
 * | [DispatcherModeState] | per [DefaultSimulationContext] | new instance |
 * | [DispatchDecisionListenerHub] | per [DefaultSimulationContext] | new instance |
 * | [SemiAutoApprovalGateway] | per [DefaultSimulationContext] | new instance |
 * | [DelegatingSimulationController] | per [DefaultSimulationContext] | new instance |
 * | [AgentDriverLoopHolder] | per [DefaultSimulationContext] | new, empty instance |
 * | [ModelProfileHolder] | per [DefaultSimulationContext] | new, empty instance |
 * | [ContextSlots] | per [DefaultSimulationContext] | new, empty instance |
 * | [SinkHolder] | per [DefaultSimulationContext] | new instance |
 * | [CycleHistory] | per [DefaultSimulationContext] | new instance |
 * | [KoogAgentFactory] | per [DefaultSimulationContext] | [KoogAgentFactory] |
 * | [RunSnapshotStore] | per [DefaultSimulationContext] | [DefaultRunSnapshotStore] |
 * | [DispatcherRunRecorder] | per [DefaultSimulationContext] | [DefaultDispatcherRunRecorder] |
 *
 * **Note:** Per-context `KoogDispatchAgent` binding does not exist because agent creation is a
 * `suspend` function and cannot be directly wired in a Koin module (which is not a suspend
 * context). Instead, callers retrieve [KoogAgentFactory] from the scope and call
 * `factory.createAgent(context)` in their own suspend context.
 *
 * ### Scope rationale
 *
 * Singletons are stateless or explicitly shared-by-design components: the Ollama config and
 * executor, the tool registry and the agent service. The rule-based dispatcher and planner are
 * factories parameterised with the station's [StationCapacity] (Issue #1303): resolve them with
 * `get<DispatcherPlanner> { parametersOf(StationCapacity(loop.stationCapacity)) }`.
 * Everything else is scoped per [DefaultSimulationContext] because it holds live references or
 * per-simulation state (ports, command queues, mode/approval state, the agent factory), so
 * concurrent simulations (e.g. in tests) never cross-wire.
 */
val dispatcherAgentModule: Module =
	module {
		// Dispatcher: a factory parameterised with the station's StationCapacity (Issue #1303).
		// RuleBasedDispatcher is a pure function of its observation, but its admission cap belongs
		// to the station: 2 on vyhybna, 4 on Cerveny Ujezd. A singleton fixed every station at the
		// vyhybna default. The caller passes the capacity explicitly — the wiring layer takes it
		// from its own loop (ShuntingLoop.stationCapacity) — rather than this binding looking up a
		// declared StationCapacity: in Koin 3.5 a declared instance is served to later contexts
		// that declare none (Issue #1317). Resolving without the parameter fails, so no caller can
		// fall back to the vyhybna default by accident.
		factory<Dispatcher> { (capacity: StationCapacity) -> RuleBasedDispatcher(maxConcurrentTrains = capacity.value) }

		// DispatcherPlanner — pluggable planning interface; same StationCapacity parameter.
		// Default is RuleBasedPlanAdapter wrapping the Dispatcher factory above.
		// Swap this binding to plug in a search-based or LLM-backed planner.
		factory<DispatcherPlanner> { (capacity: StationCapacity) ->
			RuleBasedPlanAdapter(get<Dispatcher> { parametersOf(capacity) })
		}

		// AgentService: global singleton for creating Koog agents. DefaultAgentService builds a
		// real Koog AIAgent, so it needs the Ollama executor + config singletons bound below.
		// No Spring Boot: uses lightweight Koin DI instead.
		single<AgentService> { DefaultAgentService(get(), get()) } // OllamaSimpleExecutor, OllamaExecutorConfig

		// Per-run knobs read from -D system properties, falling back to the committed
		// dispatcher-defaults.properties resource and then to the code constant (Issue #834,
		// SP2c.11 — see DispatcherRunConfig's "Configuration precedence" KDoc). Absent -D
		// properties and an absent/unchanged resource reproduce the previous defaults exactly,
		// so a plain `java -jar … example shuntingLoopAI 600` is unchanged.
		single<DispatcherRunConfig> { DispatcherRunConfig.fromProperties() }

		// The declared model profile of an LLM run (Issue #1587): resolved synchronously from the model tag (the -D
		// model, else the `model` of dispatcher-defaults.properties) with no call to Ollama, -D flags applied. Only
		// the LLM wiring resolves it (lazily, through the bindings below); a rule-based arm never reads it (ruling
		// R8 of #1485). A tag with no shipped profile throws here, so the LLM run does not start, unless
		// -Dinterlocksim.dispatcher.profile=<id> names one.
		single<DispatcherModelProfile> {
			DispatcherModelProfiles.shipped.resolve(defaultModel = OllamaExecutorConfig.default().modelName)
		}

		// Ollama executor configuration (singleton): the endpoint from OLLAMA_BASE_URL (machine configuration), the
		// model-dependent values (derived tag, temperature, num_ctx, think, iterations, timeout) from the declared
		// model profile, whose -D flags already won (Issue #1587).
		single<OllamaExecutorConfig> { OllamaExecutorConfig.default().forProfile(get<DispatcherModelProfile>()) }

		// Ollama executor backend (singleton).
		// Wraps Koog's simpleOllamaAIExecutor for local LLM inference.
		// Lazy-initialized on first access (defers network connectivity check).
		// All agents share the same Ollama-backed executor (heavyweight stateful resource).
		// Issue #1072: onClose closes the underlying PromptExecutor/OllamaClient when stopKoin()
		// runs (JVM shutdown hook / test teardown), so daemon worker threads do not outlive the
		// container. Per-run cleanup still goes through KoogAgentPlanAdapter.releaseAgent() —
		// never close this singleton mid-session while a second GUI start may still need it.
		single<OllamaSimpleExecutor> { OllamaSimpleExecutor(get()) } withOptions {
			onClose { it?.close() }
		}

		// Issue #1342: reads the LLM run's model profile (the derived tag's Modelfile hash and
		// num_predict) from Ollama's /api/show once at run start. Stateless: each fetch builds and
		// closes its own short-lived client, so one instance serves every context.
		single<ModelfileHashSource> { OllamaModelfileHashSource(get<OllamaExecutorConfig>().ollamaEndpoint) }

		// Tool group registry (singleton).
		// Registry logic is stateless; it just coordinates tool assembly per context.
		// Actual tools (perception/actuator) are assembled per-context below.
		single<ToolGroupRegistry> { ToolGroupRegistry() }

		scope<DefaultSimulationContext> {
			// NetworkPerceptionPort (scoped per context).
			// Reads current signal/block state from the simulation environment.
			// Each context gets its own perception port instance with its own
			// perception/block/train state snapshots.
			scoped<NetworkPerceptionPort> {
				val context = requireContextSource()
				DefaultNetworkPerceptionPort(
					env = context,
					// Interface-based lookup, no reflection.
					// See mainProcessActiveTrains() for rationale.
					activeTrains = { mainProcessActiveTrains(context) }
				)
			}

			// NetworkActuatorPort (scoped per context).
			// Commands for routes, signals, and switches route through the interlocking's
			// safety logic. Each context gets its own actuator port instance with its own
			// routing services and dynamic wrappers.
			scoped<NetworkActuatorPort> {
				val context = requireContextSource()
				// Issue #1459: built exactly as wireSynchronousDispatcher builds it -- one branch from the
				// endpoint name to PathReservationService.reservePath for every caller (tool → queue →
				// applier → port), no facade.
				DefaultNetworkActuatorPort(env = context)
			}

			// CommandCorrelationMap (scoped per context).
			// Identity-keyed side map that correlates DispatchDecisions from post time (driver
			// thread) to apply time (sim thread), enabling outcome attribution.
			scoped<CommandCorrelationMap> { CommandCorrelationMap(cycles = get()) }

			// CorrelationCycleCounter (Issue #1620): the context's correlation-cycle clock, owned by its
			// DispatcherRuntime. KoogAgentPlanAdapter advances it before each LLM cycle; the correlation map, the
			// routing hand-off and KoogAgentFactory's rejection records read it.
			scoped<CorrelationCycleCounter> { get<DispatcherRuntime>().correlationCycles }

			// ActuatorCommandQueue: one thread-safe handoff queue per simulation context, wired
			// with the CommandCorrelationMap so every postAll() registers decisions for later
			// outcome correlation.
			scoped<ActuatorCommandQueue> { ActuatorCommandQueue(correlationMap = get()) }

			// RoutingHandOff (Issue #1481): the LLM arm's high-level hand-off, one per context. KoogAgentFactory's
			// actuator tools post to it and AgentLoopDriver hands each cycle over from it to the routing thread, so
			// no LLM decision reaches the ActuatorCommandQueue. Its tick index is the context's correlation cycle, which
			// KoogAgentPlanAdapter advances before each LLM cycle, as the old path stamped it (Issue #1620).
			scoped<RoutingHandOff> {
				val cycles = get<CorrelationCycleCounter>()
				RoutingHandOff { cycles.current() }
			}

			// AppliedOutcomeChannel (scoped per context).
			// Bounded ring buffer that receives outcomes published by DispatchDecisionApplier (sim
			// thread). Drained from two places: DispatcherObservationProjector on the next
			// captureOnSimThread call (test-only DispatchTickLoop path, populates
			// DispatcherObservation.appliedOutcomes) and KoogDispatchAgentImpl.buildUserPrompt on
			// the dispatcher-agent-driver thread (the live path — see the KoogAgentFactory binding
			// below, which wires the SAME instance).
			scoped<AppliedOutcomeChannel> { AppliedOutcomeChannel() }

			// ActionOutcomeAggregator (scoped per context).
			// Production ActionOutcomeSink wired into DispatchDecisionApplier so per-action
			// attribution data (author, phase, ApplyFailureCode) actually reaches a live consumer
			// instead of only being observed by tests.
			scoped<ActionOutcomeAggregator> { ActionOutcomeAggregator() }

			// DispatchLoopSensorPort (scoped per context), backing KoogAgentFactory's
			// queued_trains/block_inputs tools. MainProcessDispatchLoopSensorPort resolves
			// context.mainProcess lazily at query time (always after
			// context.setMainProcess(loop) has run) via the interface-based lookup pattern (see
			// mainProcessActiveTrains / ProvidesDispatchLoopObservation).
			scoped<DispatchLoopSensorPort> {
				val context = requireContextSource()
				MainProcessDispatchLoopSensorPort(context)
			}

			// DispatcherObservationProjector — the single sim-thread-captured perception value
			// that replaces query-tool-based perception. Scoped, never single: it holds
			// context-bound live references (NetworkPerceptionPort, DispatchLoopSensorPort,
			// PathReservationRegistry, and the SimulationEnvironment itself for the switch grid
			// walk) and small per-train "waiting since" bookkeeping that must not leak across
			// concurrent simulations. PathReservationRegistry comes from the navigation module
			// (CoreModule.kt), which shares this same DefaultSimulationContext scope. Also wired
			// with the AppliedOutcomeChannel as outcomeFeed so applied outcomes flow into each
			// tick's observation.
			scoped<DispatcherObservationProjector> {
				val context = requireContextSource()
				DispatcherObservationProjector(
					perceptionPort = get(),
					dispatchLoopSensorPort = get(),
					pathReservationRegistry = get<PathReservationRegistry>(),
					environment = context,
					outcomeFeed = get<AppliedOutcomeChannel>()
				)
			}

			// Downstream code (renderers, annotators, validators) depends on the narrower
			// DispatcherObservationSource interface only, never on DispatcherObservationProjector
			// directly.
			scoped<DispatcherObservationSource> { get<DispatcherObservationProjector>() }

			// DispatcherModeState — dispatcher operating mode controller. One per context for
			// independent mode management across concurrent simulations. Defaults to AUTO mode;
			// can be overridden to SEMI_AUTO (require human approval) or MANUAL (monitor-only, no
			// automatic routing). The GUI DispatcherControlPanel binds to this state to display
			// and allow mode selection.
			scoped<DispatcherModeState> { DispatcherModeState() }

			// DispatchDecisionListenerHub — mutable sink that bridges the sim-thread
			// DispatchDecisionApplier to the GUI DispatcherControlPanel. The applier captures this
			// scoped instance at construction (ExampleRegistry.wireDispatcherAgent) and calls
			// onDecisionApplied for each applied decision; the GUI later points setSink at a
			// lambda that pushes the decision to the panel on the EDT. Headless/console runs
			// leave the sink null (no-op). One per context so concurrent sims never cross-wire.
			scoped<DispatchDecisionListenerHub> { DispatchDecisionListenerHub() }

			// SemiAutoRowHolder (Issue #1619) — the SEMI_AUTO rows: the routing thread and the inline applier hold a
			// translated row there, the GUI DispatcherControlPanel approves or rejects it on the EDT, and the drain takes
			// it at the next control step. Nothing waits for the operator. One per context, never single.
			scoped<SemiAutoRowHolder> { SemiAutoRowHolder() }

			// Late-bound pacing controller for the agent-driver loop. Wiring layers (e.g.
			// :desktop-ui's ExampleRegistry.wireDispatcherAgent) hand this to AgentLoopDriver at
			// context-creation time; the GUI attaches the live SimulationRunner as delegate when
			// the run starts, pacing the agent loop with the existing real-time sync (speed
			// multiplier, pause). One per context so concurrent simulations pace independently.
			scoped<DelegatingSimulationController> { DelegatingSimulationController() }

			// AgentDriverLoopHolder (Issue #1317) — one empty slot per context; the wiring layer
			// (ExampleRegistry.wireDispatcherAgent) installs the loop it builds. Bound here, not
			// published with Scope.declare: a declared instance is served to every later context
			// that declares none, so a dispatcher-free run would see an earlier run's loop.
			scoped<AgentDriverLoopHolder> { AgentDriverLoopHolder() }

			// DispatcherRuntime (Issue #1585) — the lifecycle of the context's dispatcher thread. The wiring layer
			// (ExampleRegistry.wireDispatcherAgent) creates it eagerly and publishes it; hosts start it before the run
			// and stop it in a finally. Scoped, never single (#1317); the onClose stops it as a backstop, as the
			// executor's onClose does above.
			scoped<DispatcherRuntime> { DispatcherRuntime() } withOptions {
				onClose { it?.stop() }
			}

			// ModelProfileHolder (Issue #1531) — the run's one model-profile read. An LLM example
			// starts it (ExampleRegistry.declareLlmToolCallingRecorder) without waiting; the driver
			// loop awaits it before its first cycle and the recorder at every snapshot. A rule-based
			// run never starts it, so it makes no /api/show call. Scoped for the same reason as
			// AgentDriverLoopHolder above: a declared instance would leak to later contexts.
			scoped<ModelProfileHolder> { ModelProfileHolder() }

			// ContextSlots (Issue #1348) — the same per-context fix for every other instance a wiring
			// layer publishes (measuring planner, pacing controller, snapshot signal, orphan sweeper,
			// agent loop driver, station capacity). Scope.publish / publishedOrNull use it.
			scoped<ContextSlots> { ContextSlots() }

			// SinkHolder — one per context, shared by the four actuator tools and
			// KoogAgentPlanAdapter. KoogAgentFactory installs the queue-posting wrapper on its
			// `current` at agent construction; KoogAgentPlanAdapter reads its per-cycle emission
			// counter to decide whether the LLM acted via tools (and thus whether the rule-based
			// fallback must run). Defaults to EmittedActionSink.NO_OP until the factory wires it.
			// maxActionsPerTick is enforced here (the model could otherwise emit without bound).
			scoped<SinkHolder> { SinkHolder(maxActionsPerTick = get<DispatcherModelProfile>().maxActionsPerTick) }

			// Bounded per-cycle history on the live path. One per context, written by
			// KoogAgentPlanAdapter and read by the agent it built — the same
			// two-objects-one-thread sharing pattern as SinkHolder above.
			scoped<CycleHistory> { CycleHistory(capacity = get<DispatcherRunConfig>().historyN) }

			// KoogAgentFactory (per-context builder, receives tools/config).
			// Factory is scoped because it receives context-scoped dependencies (ports, tools).
			// Each context gets its own factory instance.
			// Resolve it before setMainProcess/run: for REVISED_STRUCTURAL resolution runs the
			// reservation target query (Issue #1301, see preparedEntryJourney below).
			scoped<KoogAgentFactory> {
				KoogAgentFactory(
					toolRegistry = get(), // Singleton
					ollamaConfig = get(), // Singleton
					agentService = get(), // Singleton
					perceptionPort = get(), // Scoped to this context (live port)
					commandQueue = get(), // Scoped to this context
					dispatchLoopSensorPort = get(), // Scoped to this context
					sinkHolder = get(), // Scoped to this context (shared with KoogAgentPlanAdapter)
					// Issue #1481: the tools' decisions go to the routing hand-off, never to the ActuatorCommandQueue.
					emissionPoster = get<RoutingHandOff>(),
					// Resolved lazily per rejection, not captured here: ExampleRegistry declares the
					// correctly-armed recorder AFTER resolving this factory, so an eagerly-captured
					// instance would be the default rule-based one.
					runRecorderProvider = { getOrNull<DispatcherRunRecorder>() },
					cycleHistory = get(), // Scoped to this context (shared with KoogAgentPlanAdapter)
					// Same scoped AppliedOutcomeChannel instance wireDispatcherAgent (ExampleRegistry)
					// hands to DispatchDecisionApplier as its outcomeSink below — this is what closes
					// the live feedback loop end to end.
					outcomeFeed = get<AppliedOutcomeChannel>(),
					// Which system-prompt revision this run assembles (#834, SP2c.11): a value of the declared
					// model profile since Issue #1587; a -D promptVariant flag still selects the A/B arm.
					promptVariant = get<DispatcherModelProfile>().promptVariant,
					// Issue #1155: the loop's own admission cap, declared by the wiring layer
					// (ExampleRegistry.wireDispatcherAgent) after this factory is resolved — so read
					// lazily, like runRecorderProvider above.
					stationCapacityProvider = { publishedOrNull<StationCapacity>() },
					// Issue #1588: the V2 tools' route table and snapshot, published by the LLM wiring before run().
					v2InputsProvider = { publishedOrNull<V2ToolInputs>() },
					// Issue #1637: the profile's calibration factor of the prompt budget.
					promptTokenFactor = get<DispatcherModelProfile>().promptTokenFactor,
					// Issue #1249: the profile's warning lead time of the V2 YOUR ROUTES block.
					routeWarningLeadSimSeconds = YourRoutesSources.warningLeadOf(get<DispatcherModelProfile>()),
					// Issue #1249 (ruling D3): the orphan sweeper's deadline, published by the wiring layer
					// (ExampleRegistry.wireDispatcherAgent) after this factory is resolved.
					routeDeadlineSourceProvider = { YourRoutesSources.deadlineSourceOf(this) },
					// Issue #1301: the structural worked example runs the reservation target query,
					// which must not run on the dispatcher thread once the simulation runs. The example
					// setup resolves this factory while it builds the run (ExampleRegistry's
					// createLlmPlanner, before setMainProcess and run), so it is computed here, on that
					// thread, and only for the variant that renders it.
					preparedEntryJourney =
						if (KoogAgentFactory.workedExampleSourceOf(get<DispatcherModelProfile>().promptVariant).needsEntryJourney) {
							PreparedEntryJourney.of(requireContextSource())
						} else {
							null
						},
					// Issue #1620: the context's correlation-cycle clock stamps a coded tool rejection.
					correlationCycles = get()
				)
			}

			// Per-run JSON sink. Scoped rather than single so it shares the recorder's lifetime.
			// The sweep driver points runs at its own output directory so a sweep's gate is
			// computed over that sweep's runs only, and not over whatever earlier diagnostic runs
			// happen to be lying in the default directory.
			scoped<RunSnapshotStore> {
				val root = get<DispatcherRunConfig>().runsRoot
				if (root == null) DefaultRunSnapshotStore() else DefaultRunSnapshotStore(Path.of(root))
			}

			// DispatcherRunRecorder (scoped per context).
			// One run recorder per simulation context — the Koin scope boundary replaces any
			// need for a reset() method. Each context gets an independent recorder with its own
			// counters and runId; singletons would merge counters across concurrent simulations.
			// RunParameters are seeded with conservative defaults matching the rule-based arm;
			// LLM arms will override them when they wire a KoogAgentPlanAdapter.
			scoped<DispatcherRunRecorder> {
				DefaultDispatcherRunRecorder(
					// Honour a sweep-assigned run id here too, not only in the LLM example's
					// override — the rule-based baseline is a grid cell like any other and its
					// runs have to be resumable by the same file-name scan.
					runId = get<DispatcherRunConfig>().runId ?: UUID.randomUUID().toString(),
					arm = DispatcherArm.RULE_BASED,
					// Report what this run was actually given — see ruleBasedRunParameters's KDoc.
					params = ruleBasedRunParameters(get<DispatcherRunConfig>())
				)
			}

			// Agent creation is deferred to caller code because createAgent is a suspend
			// function. This allows callers to create agents when appropriate in their suspend
			// context. In practice, AgentLoopDriver calls factory.createAgent(context) when it's
			// ready.
		}
	}
