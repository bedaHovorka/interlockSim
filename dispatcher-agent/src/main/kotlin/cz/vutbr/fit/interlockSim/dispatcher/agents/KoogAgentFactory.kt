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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelPrewarmer
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastRefusalBoard
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.Station
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Factory for creating per-context Koog dispatch agents.
 *
 * ## Tool surface
 *
 * [createAgent] builds a [SinkHolder] initialized with a queue-posting wrapper that converts
 * every [DispatchAction] emitted by the four actuator tools into a [cz.vutbr.fit.interlockSim.command.HighLevelCommand]
 * and posts it to [emissionPoster] (the routing hand-off on the LLM arm, Issue #1481). The agent receives exactly
 * four tools from [ToolGroupRegistry.assembleAllTools]: `approve_train`, `request_route`, `cancel_route`, `no_op`.
 * No perception tools and no dispatch-loop sensor tools are bundled in for the LLM; they are
 * assembled separately for other uses if needed.
 *
 * @property toolRegistry Tool group registry (singleton, injected into scope)
 * @property ollamaConfig Ollama executor config (singleton, global model/endpoint)
 * @property agentService Agent creation service (singleton, handles Koog wiring)
 * @property perceptionPort Live sensor port for network perception (scoped per context). Passed
 *   through unchanged to the actuator tools so they can pre-validate train ids in-turn; static
 *   topology itself is read from the [DefaultSimulationContext] argument, not through this port.
 * @property dispatchLoopSensorPort Dispatch-loop sensor port for this context. Retained for
 *   topology reads and future use; dispatch-loop sensor tools (`queued_trains`/`block_inputs`)
 *   are NOT added to the LLM's tool surface.
 * @property sinkHolder Per-context shared [SinkHolder] for the four actuator tools. Holds the
 *   posting wrapper installed here so every actuator tool's `emit` posts its converted
 *   [cz.vutbr.fit.interlockSim.command.HighLevelCommand] to [emissionPoster]; the same instance is
 *   read by [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] to detect via
 *   the per-cycle emission counter whether the LLM acted via tools (and therefore the
 *   rule-based fallback must not double-dispatch).
 */
class KoogAgentFactory(
	private val toolRegistry: ToolGroupRegistry,
	private val ollamaConfig: OllamaExecutorConfig,
	private val agentService: AgentService,
	private val perceptionPort: NetworkPerceptionPort,
	private val dispatchLoopSensorPort: DispatchLoopSensorPort,
	private val sinkHolder: SinkHolder,
	/**
	 * Where the posting wrapper puts the actuator tools' decisions (Issue #1481). The LLM arm passes the
	 * high-level hand-off ([cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff]), which collects the
	 * cycle's emissions and hands them to the routing thread with the cycle's returned batch. A factory built
	 * outside a run gets a [DirectDecisionHandOff] of its own, which nothing drains (Issue #1620: before, the
	 * context's never-drained command queue); it is no routing hand-off, so [checkWiring] still refuses a V2 factory
	 * built without one.
	 */
	private val emissionPoster: DecisionPoster = DirectDecisionHandOff(),
	/**
	 * Optional per-run recorder receiving every coded in-turn tool rejection.
	 *
	 * The live path rejects arguments at the tool boundary and nowhere else — the tools' pre-checks
	 * are the only validator stage of an LLM run — so without this the per-run JSON's
	 * `rejectionsByCode` would be structurally always empty.
	 *
	 * Resolved **lazily, per rejection** rather than captured at construction. `ExampleRegistry`
	 * overrides the scoped recorder with the correct arm *after* it has already resolved this
	 * factory (it needs the factory to build the planner first), so a field captured in the
	 * constructor would hold the module's default rule-based recorder — a different instance from
	 * the one the run actually persists, and rejections would be counted into an object nobody ever
	 * writes. A provider makes the wiring order irrelevant.
	 *
	 * Returns `null` for agents built outside a run (tests, tooling); the tool surface is unaffected
	 * either way.
	 */
	private val runRecorderProvider: () -> DispatcherRunRecorder? = { null },
	/**
	 * Bounded per-cycle history handed to the built agent and written by
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] after each cycle.
	 * Shared per context exactly like [sinkHolder], and for the same reason: the writer and the
	 * reader are two different objects on the same driver thread.
	 *
	 * Defaults to a disabled history so agents built outside a run behave as before this history
	 * existed.
	 */
	private val cycleHistory: CycleHistory = CycleHistory(capacity = 0),
	/**
	 * Optional per-context feed of previously-applied outcomes, threaded straight through to
	 * [AgentService.createDispatchAgent] exactly like [cycleHistory] above (same per-context
	 * scoped-sharing rationale). `null` by default so agents built outside a run (tests, tooling)
	 * behave as before this feed existed.
	 */
	private val outcomeFeed: AppliedOutcomeFeed? = null,
	/**
	 * Which revision of the system prompt this factory assembles (#834, SP2c.11).
	 *
	 * Defaults to [PromptVariant.DEFAULT] ([PromptVariant.BASELINE]) so a factory built without an
	 * opinion — every test that predates this seam, and every caller outside a configured run —
	 * produces the exact prompt PR #896 shipped. The live path receives the per-run value through
	 * [cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig.promptVariant], which resolves
	 * `-D` system property > committed `dispatcher-defaults.properties` > code constant like every
	 * other run knob; nothing here introduces a second configuration channel.
	 */
	private val promptVariant: PromptVariant = PromptVariant.DEFAULT,
	/**
	 * The running loop's admission cap, when the wiring layer declared one (Issue #1155; see
	 * [StationCapacity]). Resolved lazily in [createAgent], like [runRecorderProvider], because the
	 * wiring layer declares it after this factory is resolved. `null` (the default, and every agent
	 * built outside a run) falls back to the topology value — see [stationCapacityOf].
	 */
	private val stationCapacityProvider: () -> StationCapacity? = { null },
	/**
	 * The structural worked example, computed before the run (Issue #1301; see
	 * [PreparedEntryJourney]). Read only by [PromptVariant.REVISED_STRUCTURAL]. `null` — the default,
	 * for every factory built outside a run, and a wiring defect for a live REVISED_STRUCTURAL run —
	 * never computes the journey in [createAgent] (the reservation target query must not run on the
	 * dispatcher thread): the fail-soft rule-only example is rendered instead and the mis-wiring
	 * logged at ERROR level. The correct wiring computes it — the
	 * [cz.vutbr.fit.interlockSim.dispatcher.di.dispatcherAgentModule] KoogAgentFactory binding.
	 */
	internal val preparedEntryJourney: PreparedEntryJourney? = null,
	/**
	 * The V2 tools' pre-check inputs (Issue #1588): the route table built at wiring and the published snapshot,
	 * declared by the wiring layer after this factory is resolved, so read lazily, like [stationCapacityProvider].
	 * Read only for a [ToolSurface.V2] variant; such a factory without them fails [checkWiring], which the wiring
	 * layer calls before the run starts (the lazy [createAgent] would only give silent cycles).
	 */
	private val v2InputsProvider: () -> V2ToolInputs? = { null },
	/**
	 * The model profile's calibration factor of the prompt budget (`promptTokenFactor`, Issue #1637): the static
	 * parts are measured with it at [createAgent], and the agent cuts its dynamic parts with it.
	 */
	private val promptTokenFactor: Double = 1.0,
	/**
	 * The model profile's warning lead time in simulated seconds (`warningLeadTimeSimSeconds`, Issue #1249), handed
	 * to the agent for its V2 YOUR ROUTES block; `null` flags no route. The Koin binding reads it through
	 * [YourRoutesSources.warningLeadOf].
	 */
	private val routeWarningLeadSimSeconds: Double? = null,
	/**
	 * The orphan sweeper's deadline per owner (`OrphanReservationSweeper.deadlineOf`, Issue #1249 ruling D3): YOUR
	 * ROUTES shows the earlier of it and the kernel's. Published after this factory is resolved, so read lazily at
	 * [createAgent], like [stationCapacityProvider]; `null` (no sweeper) shows the kernel deadline alone. The Koin
	 * binding reads it through [YourRoutesSources.deadlineSourceOf].
	 */
	private val routeDeadlineSourceProvider: () -> ((String) -> Double?)? = { null },
	/**
	 * The context's correlation-cycle clock (Issue #1620): the cycle a coded tool rejection is stamped with (see
	 * [recordRejection]). The Koin binding passes the context's [CorrelationCycleCounter], the one
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] advances; a factory built outside a run gets
	 * its own, which stays at 0.
	 */
	private val correlationCycles: CorrelationCycleCounter = CorrelationCycleCounter(),
	/** Where the dispatcher dock reads the last refusal per train (Issue #1937); a tool rejection is one of them. */
	private val lastRefusalBoard: LastRefusalBoard? = null
) {
	/** The V2 tools' inputs; [checkWiring] has failed the run start before a V2 factory gets here without them. */
	private fun v2Inputs(): V2ToolInputs =
		checkNotNull(v2InputsProvider()) {
			"A ${ToolSurface.V2} prompt variant needs the route table built at wiring (V2ToolInputs); none was declared"
		}

	/**
	 * Fails at wiring, before the run starts, when this factory's arm is mis-wired ([checkAgentWiring]): a
	 * [ToolSurface.V2] variant without the published [V2ToolInputs] or without a [RoutingHandOff] as its emission
	 * poster (Issue #1588). The wiring layer calls it after it has published the V2 inputs; [createAgent] runs
	 * lazily on the first cycle, where a failure would only become a silent cycle.
	 *
	 * @throws IllegalStateException when the arm is mis-wired
	 */
	fun checkWiring() = checkAgentWiring(promptVariant.toolSurface, v2InputsProvider(), emissionPoster)

	/**
	 * [checkWiring] plus the prompt budget (Issue #1637): a static prompt part of this factory on [context] over its
	 * budget ([PromptBudget.requireStaticPartsFit]) fails here, at wiring, before the run starts; [createAgent]
	 * would only turn it into a silent cycle on every cycle. The wiring layer calls this one.
	 *
	 * @throws IllegalStateException when the arm is mis-wired or a static part is over its budget
	 */
	fun checkWiring(context: DefaultSimulationContext) {
		checkWiring()
		val assembly = assemble(context)
		assembly.promptBudget.requireStaticPartsFit(assembly.staticParts)
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/**
		 * Builds the DISPATCHER system prompt for [variant].
		 *
		 * Selection only — each variant's text lives in its own builder below, so the two can never
		 * partially bleed into each other and [PromptVariant.BASELINE] stays reproducible byte for
		 * byte. Wording within a variant is subject to agent-architect review; only the stable
		 * phrases [KoogAgentFactoryTest] asserts on are load-bearing.
		 *
		 * Not a precomputed constant: [maxActions] is read per call from the [SinkHolder] instance
		 * [createAgent] was constructed with, so the stated budget can never drift from what
		 * [SinkHolder.tryEmit] actually enforces — [SinkHolder] itself is built from
		 * [cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig.maxActionsPerTick] by
		 * [cz.vutbr.fit.interlockSim.dispatcher.di.DispatcherAgentModule]'s existing scoped
		 * wiring, so this threads the real per-run value with no new DI path. That property is
		 * variant-independent by construction: every variant interpolates the same [maxActions]
		 * argument, never a literal. [stationCapacity] (the concurrent-train admission ceiling) is
		 * interpolated the same way: [createAgent] passes the value of the station the agent runs on
		 * ([stationCapacityOf]), the same value the loop's own admission gate enforces, so the LLM and
		 * rule-based arms never disagree about it. Until Issue #1155 every variant read vyhybna's
		 * [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS] (2) here, on every station; on vyhybna
		 * the station value is still 2, so both variants' text there is byte-identical to before.
		 *
		 * ## No-menu compliance
		 *
		 * Every variant's procedure and rules are dash-bulleted, never numbered (`^\s*\d+[.)]\s` is
		 * forbidden), and the text avoids "option"/"optional"/"choose one"/"select" everywhere —
		 * [LivePromptNoMenuTest] locks this against regression on the real, assembled prompt, for
		 * every variant.
		 *
		 * ## Queued trains carry no destination clause in any variant
		 *
		 * [CycleMessageRenderer.renderQueuedTrainLine] deliberately renders a queued train as
		 * approve-only, naming no topology endpoint at all — no admission step below may imply
		 * otherwise, so none of them mentions a queued train's exit.
		 */
		internal fun buildSystemPrompt(
			maxActions: Int,
			variant: PromptVariant,
			stationCapacity: Int
		): String =
			when (variant) {
				PromptVariant.BASELINE -> {
					buildBaselineSystemPrompt(maxActions, stationCapacity)
				}

				PromptVariant.REVISED, PromptVariant.REVISED_STRUCTURAL -> {
					buildRevisedSystemPrompt(maxActions, stationCapacity)
				}

				PromptVariant.V2, PromptVariant.V2_REAL_CALLS -> {
					V2SystemPrompt.build(maxActions, stationCapacity)
				}
			}

		/**
		 * Where [variant]'s worked `request_route` examples come from (Issue #1301).
		 *
		 * The one variant-dependent input of the STATION TOPOLOGY block: [PromptVariant.BASELINE] and
		 * [PromptVariant.REVISED] keep the alphabetical examples they were measured with, byte for
		 * byte; [PromptVariant.REVISED_STRUCTURAL] differs from [PromptVariant.REVISED] only here.
		 */
		internal fun workedExampleSourceOf(variant: PromptVariant): WorkedExampleSource =
			when (variant) {
				PromptVariant.BASELINE, PromptVariant.REVISED, PromptVariant.V2, PromptVariant.V2_REAL_CALLS -> {
					WorkedExampleSource.ALPHABETICAL
				}

				PromptVariant.REVISED_STRUCTURAL -> {
					WorkedExampleSource.STRUCTURAL
				}
			}

		/**
		 * The admission cap of the station [context] runs (Issue #1155).
		 *
		 * The running loop's own gate wins ([loopCapacity], declared by the wiring layer as a
		 * [StationCapacity]; it already honours a scenario override), so the prompt states exactly the
		 * cap the simulation enforces. Without a declared value — Praha, which needs the SP10 loop, and
		 * every agent built outside a run — the topology value [Station.capacity] is used. A network
		 * with no station track has no topology capacity at all (`0`); it falls back to
		 * [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS] with a warning rather than telling the
		 * model that no train may ever be admitted.
		 */
		internal fun stationCapacityOf(
			context: DefaultSimulationContext,
			loopCapacity: Int?
		): Int {
			if (loopCapacity != null) return loopCapacity
			val topologyCapacity = Station.from(context).capacity()
			if (topologyCapacity > 0) return topologyCapacity
			logger.warn {
				"KoogAgentFactory: the network has no station track, so no topology capacity; the " +
					"dispatcher prompt states the default cap ${RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS}"
			}
			return RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS
		}

		/**
		 * The prompt exactly as PR #896 shipped it — the measurement's control arm.
		 *
		 * **Do not edit this text.** It is the zero point every [PromptVariant.REVISED] number is
		 * compared against; changing it silently moves that zero point and invalidates every
		 * comparison already recorded. A new idea belongs in a new variant, not in this function.
		 */
		private fun buildBaselineSystemPrompt(
			maxActions: Int,
			cap: Int
		): String =
			buildString {
				appendLine(
					"You are a railway dispatcher. Every call you receive is one tick: read the " +
						"cycle message, decide, act through your tools, and stop — nothing carries " +
						"forward except what you actually called a tool for."
				)
				appendLine(
					"The only actuator tools available are approve_train, request_route, " +
						"cancel_route, and no_op — there is no tool to set a signal aspect or " +
						"switch position directly; signals and switches change only as a side " +
						"effect of request_route/cancel_route. Always prioritize safety."
				)
				appendLine(
					"All entry/exit points, signals, switches, and blocks you may reference are " +
						"listed by exact name in the STATION TOPOLOGY section below. Never invent, " +
						"abbreviate, or guess a name — if you need a name you don't see there, do " +
						"not call the tool. request_route's fromEndpointName/toEndpointName " +
						"arguments accept InOut and Signal names — never a Block ID from the Blocks " +
						"list."
				)
				appendLine(
					"You have no tool for querying state: every train id, count, and position you " +
						"may act on is already written in the cycle message you are given. Only " +
						"ever pass a train id that appears there verbatim — never one taken from an " +
						"example, and never one you inferred."
				)
				appendLine(
					"At most $maxActions actions besides no_op are accepted this tick; no_op never " +
						"counts against that budget."
				)
				appendLine("On every tick, follow these steps in order:")
				appendLine(
					"- If the cycle message has an OUTCOMES OF YOUR PREVIOUS ACTIONS section, read " +
						"it first: it names what your last calls actually did."
				)
				appendLine(
					"- admission comes first: while there are queued (unapproved) trains and " +
						"fewer than $cap trains are currently active, call approve_train for queued " +
						"trains in the order listed, up to $cap total active. Queued trains take " +
						"approve_train only, nothing else."
				)
				appendLine(
					"- For each active train whose line names a NEXT SECTION to reserve, call " +
						"request_route once for it, copying the from/to names from that NEXT " +
						"SECTION clause exactly."
				)
				appendLine(
					"- a train with no NEXT SECTION line gets no route request this tick — its " +
						"line already says why (route already set, or nothing reservable yet); " +
						"leave it be."
				)
				appendLine(
					"- Call cancel_route only for a train whose reservation is no longer needed " +
						"and that is not currently standing on it. A REFUSED request in OUTCOMES " +
						"reserved nothing and needs no cancel_route."
				)
				appendLine("- Otherwise, call no_op with a brief reason.")
				appendBaselineNonNegotiableRules(maxActions)
			}.trimEnd('\n')

		/**
		 * Appends the "Rules that never bend:" section to [buildBaselineSystemPrompt]'s
		 * [StringBuilder]; factored out to keep that function within detekt's `LongMethod` budget,
		 * wording unchanged from when it lived inline. Frozen for the same reason its caller is.
		 */
		private fun StringBuilder.appendBaselineNonNegotiableRules(maxActions: Int) {
			appendLine("Rules that never bend:")
			appendLine(
				"- Reservation is not movement: request_route only reserves interlocking " +
					"resources for a train that is already active — it never admits a queued " +
					"train; only approve_train does that."
			)
			appendLine(
				"- Copy every name character-for-character from STATION TOPOLOGY or a NEXT " +
					"SECTION line — never a Block ID."
			)
			appendLine(
				"- Reserving a section that is not directly in front of a train does not " +
					"release anything that train already holds; it only locks that track " +
					"against other trains."
			)
			appendLine(
				"- This cycle's message always supersedes anything recorded earlier: where " +
					"they disagree, trust this cycle."
			)
			appendLine(
				"- Never call approve_train for a train already listed as active — " +
					"approve_train applies only to a queued train."
			)
			appendLine(
				"- Once the per-tick action budget is spent, end your turn: further tool " +
					"calls this tick are refused."
			)
			appendLine(
				"- When you have taken the actions this tick needs — never more than $maxActions " +
					"— end the tick: reply with one short plain-text sentence and make no further " +
					"tool calls. When no action is needed this tick, call no_op once and then reply " +
					"the same way. Only a plain-text reply ends the tick."
			)
			appendLine(
				"- If a tool call for a train is rejected twice in one tick, stop acting on that " +
					"train and move on or reply."
			)
			appendLine(
				"no_op is a correct and frequent answer, not a failure to act — most ticks " +
					"have nothing new to do. Repeating an action already in force is refused, " +
					"wastes the tick, and tells the next tick nothing new."
			)
		}

		/**
		 * The #834 revision of the system prompt: same guarded properties, fewer tokens, plus an
		 * explicit empty-station idle path.
		 *
		 * ## Why shorter at all
		 *
		 * Cycle latency is the binding constraint on the whole LLM arm. PR #896 measured 60-100 s
		 * per cycle against `qwen2.5:7b-instruct`, and every token of system prompt is re-read on
		 * every cycle. A slower cycle is not merely a slower run: `DefaultSnapshotSignal` keeps at
		 * most one pending control tick, so ticks that arrive while a cycle is still thinking are
		 * coalesced away and the run simply gets fewer decisions. #847 measured the same mechanism
		 * from the other side — enabling the history block alone cost roughly a fifth of the
		 * decision rate. Length is therefore a measured cost, not a style preference.
		 *
		 * ## What was cut, and why each cut is safe
		 *
		 * Redundancy only — no property that a measured failure bought was dropped:
		 *
		 * - **The action budget was stated three times** in [buildBaselineSystemPrompt] (a standalone
		 *   sentence, the "Once the per-tick action budget is spent" rule, and the "never more than
		 *   N" clause of the turn-termination rule). All three now live in one sentence that still
		 *   interpolates the same [maxActions] value #847's 146 `ACTION_LIMIT_EXCEEDED` rejections
		 *   established must be stated.
		 * - **Name discipline was stated three times** (the STATION TOPOLOGY paragraph, the
		 *   verbatim-train-id paragraph, and the "Copy every name character-for-character" rule).
		 *   Merged into one sentence that keeps both load-bearing clauses: names copied
		 *   character-for-character, and `fromEndpointName`/`toEndpointName` take an InOut or Signal
		 *   name and **never a Block ID**. #847 recorded zero `UNKNOWN_ENDPOINT`, zero
		 *   `ENDPOINT_IS_BLOCK_ID`, zero `UNKNOWN_TRAIN` and zero `BLANK_ARGUMENT` rejections, so
		 *   this is a solved problem being stated once instead of three times, not a relaxed one.
		 * - **"Reservation is not movement"** duplicated the admission step's own "queued trains take
		 *   approve_train only"; the two are now one clause on the admission bullet.
		 * - **The NEXT SECTION pair of bullets** (act on a train that has one, leave alone a train
		 *   that does not) is one bullet — #893's fix is what took journeys per run from 0 to 1-3, so
		 *   the procedure itself is untouched, only its line count.
		 * - **"Always prioritize safety"** is gone: it is the one sentence in the prompt that no
		 *   measurement ever asked for and that names no action the model can take.
		 * - **"You have no tool for querying state"** is gone. The four-tool inventory two lines
		 *   above already says which tools exist, and
		 *   [CycleMessageRenderer.render] asserts every cycle that its two train lists are
		 *   "the complete set of trains you may name this cycle". The property this sentence guarded
		 *   is therefore still stated twice; only this third statement of it is gone.
		 * - **"no_op is a correct and frequent answer…"** is gone *as a separate closing line*. The
		 *   property it carries is not: the catch-all bullet below ends "That is the correct and
		 *   expected result for such a tick, not a failure to act", which is the same claim in the
		 *   place the model reaches it — inside the procedure, at the moment it applies. Its second
		 *   half ("Repeating an action already in force is refused…") survives verbatim as a rule.
		 *
		 * ## What was NOT cut, despite being redundant, and why
		 *
		 * `no_op` is legitimised **three** times in [buildBaselineSystemPrompt] and the obvious
		 * "state it once" cut is exactly the wrong one to make here. Redundancy is cheap where
		 * compliance is already measured at 100% (the name rules, whose rejection counts #847 puts
		 * at zero) and expensive to remove where compliance was measured as *failing* — #896 measured
		 * 2-7 ticks per run ending in a bare text reply instead of the taught `no_op`. So the
		 * procedure's final bullet stays an **unconditional catch-all**, exactly as
		 * [buildBaselineSystemPrompt]'s "- Otherwise, call no_op with a brief reason." is.
		 *
		 * An earlier cut of this revision narrowed that bullet to the empty-station case ("no queued
		 * trains, and no active train with a NEXT SECTION line"). That leaves a real and routine
		 * state uncovered: `queued > 0` **and** `active == cap` **and** no active train has a NEXT
		 * SECTION line, which any run with more than `cap` trains reaches regularly. Admission's
		 * guard is false (the station is full), routing's is false, cancelling's is false, and the
		 * narrowed idle bullet is false *because queued trains exist* — no bullet would fire and the
		 * prompt would say nothing at all. The model then replies in plain text,
		 * [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] sees no emission, and
		 * the tick is scored `RULE_FALLBACK` — the very outcome #834 exists to reduce.
		 *
		 * ## What was kept, and what was added
		 *
		 * Kept verbatim in substance: the turn-termination affordance (before it, the model never
		 * ended a turn — zero `no_op` calls ever and iteration exhaustion in 3-4 of 5 cycles), the
		 * two-rejections-stop rule, the terminal never-approve-an-active-train directive, the
		 * explicit interpolated action budget, and the whole `NEXT SECTION` procedure. The
		 * turn-termination sentence moved *up* into the opening framing rather than sitting last in
		 * the rules: it is the instruction whose absence broke every cycle, and it now occupies the
		 * most salient position in the prompt while costing fewer tokens than the rule it replaces.
		 *
		 * Added: the catch-all bullet now says what the correct output *is*, not merely that `no_op`
		 * is available. Task 1 of #834 made an **idle-station** cycle with no emissions a scored
		 * success ([cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome.LLM_NO_OP]) rather than
		 * a rule-based-fallback failure — that outcome is scoped to the idle station specifically,
		 * not to any tick without tool calls — so naming the expected output — one `no_op`, then a closing
		 * sentence — is now worth its tokens. [buildBaselineSystemPrompt]'s catch-all says only
		 * "call no_op with a brief reason", never that replying afterwards is what ends the tick nor
		 * that this is the expected result rather than a failure to act; #896 measured 2-7 ticks per
		 * run ending in a bare text reply instead of the taught `no_op`.
		 *
		 * ## This variant is a bundle, not a single-variable experiment
		 *
		 * Its stated hypothesis is length, but it also **moves** the turn-termination affordance to
		 * the first line and **adds** the idle-output instruction above. Both are deliberate and
		 * both are argued from measurements, but they are separate interventions: a difference the
		 * sweep measures between the arms cannot be attributed to token count alone. Whoever reads
		 * the sweep result must read it as "this bundle vs. #896's prompt", and isolating the three
		 * would need three more variants and three more arms.
		 */
		private fun buildRevisedSystemPrompt(
			maxActions: Int,
			cap: Int
		): String =
			buildString {
				appendLine(
					"You are a railway dispatcher. Every call you receive is one tick: read the " +
						"cycle message, act through your tools, then end the tick with one short " +
						"plain-text sentence. Only a plain-text reply ends the tick, and nothing " +
						"carries forward except what you actually called a tool for."
				)
				appendLine(
					"The only actuator tools available are approve_train, request_route, " +
						"cancel_route, and no_op — there is no tool to set a signal aspect or " +
						"switch position directly; signals and switches change only as a side " +
						"effect of request_route/cancel_route."
				)
				appendLine(
					"Copy every endpoint name character-for-character from the STATION TOPOLOGY " +
						"section below or from a NEXT SECTION line, and every train id verbatim " +
						"from the cycle message; never invent, abbreviate, or infer one. " +
						"request_route's fromEndpointName/toEndpointName take an InOut or Signal " +
						"name — never a Block ID."
				)
				appendLine(
					"At most $maxActions actions besides no_op are accepted this tick; no_op never " +
						"counts against that budget, and once the budget is spent every further " +
						"action this tick is refused — end your turn instead."
				)
				appendLine("On every tick, follow these steps in order:")
				appendLine(
					"- When the cycle message has an OUTCOMES OF YOUR PREVIOUS ACTIONS section, " +
						"read it first: it names what your last calls actually did."
				)
				appendLine(
					"- Admission comes first: while there are queued (unapproved) trains and fewer " +
						"than $cap trains are currently active, call approve_train for queued " +
						"trains in the order listed, up to $cap total active. A queued train takes " +
						"approve_train and nothing else — request_route reserves track, it never " +
						"admits a train."
				)
				appendLine(
					"- For each active train whose line names a NEXT SECTION to reserve, call " +
						"request_route once for it, copying the from/to names from that NEXT " +
						"SECTION clause exactly. A train with no NEXT SECTION line gets no route " +
						"request this tick — its line already says why (route already set, or " +
						"nothing reservable yet); leave it be."
				)
				appendLine(
					"- Call cancel_route only for a train whose reservation is no longer needed and " +
						"that is not currently standing on it. A REFUSED request in OUTCOMES " +
						"reserved nothing and needs no cancel_route."
				)
				appendLine(
					"- Otherwise — none of the steps above applied — call no_op once with a brief " +
						"reason and then reply. That is the correct and expected result for such a " +
						"tick, not a failure to act."
				)
				appendRevisedNonNegotiableRules()
			}.trimEnd('\n')

		/**
		 * Appends [buildRevisedSystemPrompt]'s "Rules that never bend:" section.
		 *
		 * Factored out for the same reason [appendBaselineNonNegotiableRules] is — detekt's
		 * `LongMethod` budget — and takes no `maxActions` argument, because the revision states the
		 * budget exactly once, up in the framing paragraphs.
		 */
		private fun StringBuilder.appendRevisedNonNegotiableRules() {
			appendLine("Rules that never bend:")
			appendLine(
				"- Never call approve_train for a train already listed as active — approve_train " +
					"applies only to a queued train."
			)
			appendLine(
				"- Reserving a section that is not directly in front of a train does not release " +
					"anything that train already holds; it only locks that track against other " +
					"trains."
			)
			appendLine(
				"- This cycle's message always supersedes anything recorded earlier: where they " +
					"disagree, trust this cycle."
			)
			appendLine(
				"- If a tool call for a train is rejected twice in one tick, stop acting on that " +
					"train and move on or reply."
			)
			appendLine(
				"- Repeating an action already in force is refused, wastes the tick, and tells the " +
					"next tick nothing new."
			)
		}
	}

	/**
	 * Create a Koog dispatch agent for the given simulation context.
	 *
	 * Assembles the four-tool actuator surface using a [SinkHolder] backed by a posting
	 * wrapper. The wrapper converts each emitted [DispatchAction] to a
	 * [cz.vutbr.fit.interlockSim.command.HighLevelCommand] and posts it to [emissionPoster]
	 * (fire-and-forget; on the LLM arm the routing hand-off, whose batch the routing thread translates and the
	 * applier carries out on the kDisco thread).
	 *
	 * Model warm-up ([OllamaModelPrewarmer.warmUp]) runs concurrently with the topology/prompt/tool
	 * assembly below rather than before it: the two are independent (warm-up is network I/O against
	 * Ollama, assembly is local CPU work). Both are joined — warm-up is awaited — *before* the final
	 * [AgentService.createDispatchAgent] call, which is the synchronization point, so overlapping
	 * the two shortens the time this suspend function takes overall without changing what it waits
	 * for before returning. `warmUp` is non-fatal: it catches every non-cancellation failure and
	 * returns normally, so the await throws only on cooperative cancellation of the driver coroutine.
	 *
	 * The warm-up is launched with `async(Dispatchers.IO)`, not plain `async`, on purpose: every
	 * real caller reaches [createAgent] through a single-threaded `runBlocking` event loop
	 * (`AgentDriverLoop`, `AgentLoopDriver`, `DelegatingSimulationController`). On such a
	 * dispatcher, a plain `async { ... }` child is merely *queued* — it only starts running once
	 * the parent coroutine suspends — so without an explicit dispatcher the child would not begin
	 * until `warmUp.await()` is reached below, after all the local assembly work has already run,
	 * defeating the overlap entirely. Explicitly dispatching to [Dispatchers.IO] starts the child
	 * on an IO thread immediately, genuinely concurrent with the assembly below.
	 * [OllamaModelPrewarmer.warmUp] already confines its own HTTP call to `Dispatchers.IO`
	 * internally, so this only changes *when* the coroutine is first dispatched, not where the
	 * network call executes — no redundant or nested dispatch.
	 *
	 * @param context Current simulation context (for static topology extraction).
	 * @return A configured Koog dispatch agent ready for dispatch decisions.
	 */
	suspend fun createAgent(context: DefaultSimulationContext): KoogDispatchAgent =
		coroutineScope {
			// A factory built outside the wiring layer is checked here too, so a V2 command is never dropped.
			checkWiring()
			// Preload the model before the dispatch timeout window; started here, awaited below.
			// Dispatchers.IO ensures this actually starts now (not merely queued) even when the
			// caller is on a single-threaded runBlocking dispatcher — see KDoc above.
			val warmUp = async(Dispatchers.IO) { OllamaModelPrewarmer.warmUp(ollamaConfig) }

			logger.debug {
				"KoogAgentFactory.createAgent: context=${context.javaClass.simpleName}, " +
					"model=${ollamaConfig.modelName}, promptVariant=$promptVariant " +
					"(SP2c.6 SinkHolder 4-tool surface)"
			}

			val assembly = assemble(context)

			// Install the posting wrapper on the per-context SinkHolder. Every DispatchAction
			// emitted by an actuator tool is converted to a HighLevelCommand and posted to
			// emissionPoster (fire-and-forget). The SinkHolder is shared by all four tools and with
			// KoogAgentPlanAdapter, which reads its per-cycle emission counter.
			// Issue #1588: a V2 tool's command goes to the hand-off as it is, with author LLM. A V2 factory has a
			// RoutingHandOff ([checkWiring], called at wiring and again at the start of this function).
			val commandPoster = emissionPoster as? RoutingHandOff
			val v2CommandPoster = commandPoster?.takeIf { promptVariant.toolSurface == ToolSurface.V2 }
			sinkHolder.current =
				EmittedActionSink { action ->
					val decisions: List<HighLevelCommand> =
						when (action) {
							is DispatchAction.ApproveTrain -> {
								listOf(HighLevelCommand.ApproveTrain(train = action.trainId))
							}

							is DispatchAction.RequestRoute -> {
								listOf(
									HighLevelCommand.RequestRoute(
										train = action.trainId,
										fromName = action.fromEndpointName,
										toName = action.toEndpointName
									)
								)
							}

							is DispatchAction.CancelRoute -> {
								listOf(HighLevelCommand.CancelTrainRoutes(train = action.trainId))
							}

							is DispatchAction.NoOp -> {
								emptyList()
							}
						}
					// Issue #1477: every command an actuator tool emits is the LLM's (a scripted
					// test planner calling the tools is LLM too; the run's command source tells
					// the two apart).
					// Issue #1630: V2's approve_train reuses this tool; its decision goes over with the V2 call beside
					// it, so an operator reject names the call. A V1 decision goes over as before (V1 text unchanged).
					if (v2CommandPoster != null) {
						v2CommandPoster.postV2Decisions(decisions, ActionAuthor.LLM, CommandOutcomeText::v2CallOf)
					} else {
						emissionPoster.postAll(decisions, ActionAuthor.LLM)
					}
				}
			// A refused post (the run has ended) reaches the tool, which then reports the command as not carried out.
			sinkHolder.commandSink = { command ->
				commandPoster?.postCommands(listOf(command), ActionAuthor.LLM) ?: false
			}
			// Issue #1639 review: an emergency a V2 tool posts carries its cycle's id and O from the same hand-off.
			sinkHolder.emergencyCycleSource = { commandPoster?.claimEmergencyCycle() }
			sinkHolder.runEnded = { commandPoster?.isRunEnded ?: false }

			val instrumentedTools = assembly.tools.map { tool -> RejectionRecordingTool(tool, ::recordRejection) }

			// Issue #1637: checked at wiring too ([checkWiring]); a factory built outside the wiring fails here.
			assembly.promptBudget.requireStaticPartsFit(assembly.staticParts)

			// Join the warm-up before building the agent: this is the documented synchronization
			// point — both warm-up (network I/O) and the local assembly above are finished before
			// the final createDispatchAgent call. warmUp is non-fatal (OllamaModelPrewarmer catches
			// every non-CancellationException failure and returns normally), so this await only
			// throws on cooperative cancellation of the driver coroutine.
			warmUp.await()

			val agent =
				agentService.createDispatchAgent(
					modelName = ollamaConfig.modelName,
					tools = instrumentedTools,
					systemPrompt = assembly.systemPrompt,
					cycleHistory = cycleHistory,
					outcomeFeed = outcomeFeed,
					stationCapacity = assembly.stationCapacity,
					messageParts =
						CycleMessageParts(
							assembly.promptBudget,
							YourRoutesBlock(routeWarningLeadSimSeconds, routeDeadlineSourceProvider() ?: { null }),
							if (assembly.promptBudget.surface == ToolSurface.V2) v2Inputs() else null,
							promptVariant.asksForRealToolCalls
						)
				)

			logger.debug { "KoogAgentFactory: created agent with ${instrumentedTools.size} tools (SP2c.6 4-tool surface)" }
			agent
		}

	/**
	 * The parts of this factory's agent that [context] fixes before the run (Issue #1637): the topology, the
	 * station's cap, the tools, the system prompt and its static parts. Built by [createAgent] and by
	 * [staticPartsOf]; it builds nothing that outlives the call.
	 */
	private fun assemble(context: DefaultSimulationContext): AgentAssembly {
		// Static topology never changes during a run — read once at agent construction.
		// The InOut/Signal names double as the valid-endpoint set request_route validates against.
		// BASELINE and REVISED make no routing call here. REVISED_STRUCTURAL renders the journey
		// prepared before the run (Issue #1301): this runs on the dispatcher thread while the
		// simulation runs, and the reservation target query must not (see PreparedEntryJourney).
		val examples = workedExampleSourceOf(promptVariant)
		val topology = describeTopology(context, examples)
		val validEndpointNames: Set<String> = (topology.inOuts + topology.signals.map { it.name }).toSet()
		// The station's own admission cap, stated in the system prompt and in every cycle message.
		val stationCapacity = stationCapacityOf(context, stationCapacityProvider()?.value)
		// Assemble the four-tool actuator surface for this context. Both ports are passed through so
		// the actuator tools can pre-validate train ids in-turn: perceptionPort supplies the active
		// trains, dispatchLoopSensorPort the queued ones. Both are existing internal ports —
		// reusing them adds no LLM-facing query tool, and ActuatorToolSurface.assertExactly below
		// still holds the surface at four.
		val surface = promptVariant.toolSurface
		val tools =
			when (surface) {
				ToolSurface.V1 -> {
					toolRegistry.assembleAllTools(
						validEndpointNames,
						sinkHolder,
						perceptionPort,
						dispatchLoopSensorPort,
						topology.blocks.map { it.name }.toSet(),
						topology.inOuts.toSet()
					)
				}

				ToolSurface.V2 -> {
					toolRegistry.assembleV2Tools(v2Inputs(), sinkHolder, perceptionPort, dispatchLoopSensorPort)
				}
			}
		// Assert the surface on the REAL tools, before decoration — the decorator is transparent
		// (it forwards name/description/parameters) but asserting first keeps the surface's contract
		// checked against what the registry actually built (Issue #1588: assertExactly(tools, version)).
		ToolSurface.assertExactly(tools, surface)
		val promptBudget = PromptBudget(surface, promptTokenFactor)
		// Serialize static topology into the system prompt once.
		val topologyPrompt =
			when (surface) {
				ToolSurface.V1 -> {
					StationTopologySerializer.toPromptText(topology, examples, promptBudget)
				}

				ToolSurface.V2 -> {
					V2SystemPrompt.topologyText(topology, V2SystemPrompt.stationTrackNames(v2Inputs().routeTable))
				}
			}
		val workedExamples =
			when (surface) {
				ToolSurface.V1 -> StationTopologySerializer.workedExamplesText(topology, examples)
				ToolSurface.V2 -> ""
			}
		// Budget is read from this factory's own sinkHolder, not a hardcoded literal — see
		// buildSystemPrompt's KDoc for why that is safe. The topology half is variant-independent
		// on purpose (#834 AC: StationTopologySerializer is untouched by the prompt rebuild) except
		// for its one named parameter, the worked-example source (Issue #1301): BASELINE and
		// REVISED render the alphabetical examples byte for byte, REVISED_STRUCTURAL the station's
		// own journey with REVISED's instruction half.
		val procedure = buildSystemPrompt(sinkHolder.maxActionsPerTick, promptVariant, stationCapacity)
		val systemPrompt = "$procedure\n\n$topologyPrompt"
		// Issue #1633: the V1 route lines are their own static part (ROUTES); the closing line of a cut route block
		// stays in STATION_TOPOLOGY. V2 renders no route block.
		val routeLines =
			when (surface) {
				ToolSurface.V1 -> {
					topology.routes.takeIf { it.isNotEmpty() }?.let { StationTopologySerializer.routeSection(it, promptBudget) }
				}

				ToolSurface.V2 -> {
					null
				}
			}
		val topologyWithoutExamples = topologyPrompt.removeSuffix(workedExamples)
		val staticParts =
			mapOf(
				PromptPart.PROCEDURE to procedure,
				PromptPart.STATION_TOPOLOGY to
					(
						routeLines?.let {
							topologyWithoutExamples.removeSuffix(it.lines + it.closing) + it.closing
						} ?: topologyWithoutExamples
					),
				PromptPart.ROUTES to (routeLines?.lines ?: ""),
				PromptPart.WORKED_EXAMPLES to workedExamples,
				PromptPart.TOOL_SCHEMAS to ToolSchemaText.of(tools)
			)
		return AgentAssembly(stationCapacity, tools, systemPrompt, promptBudget, staticParts)
	}

	/**
	 * The static prompt parts this factory wires on [context] (Issue #1637), as [createAgent] would: the procedure,
	 * the STATION TOPOLOGY, the worked examples and the tool schemas. A pure function of the factory and [context].
	 */
	internal fun staticPartsOf(context: DefaultSimulationContext): Map<PromptPart, String> = assemble(context).staticParts

	/**
	 * The static topology for [examples] (Issue #1301): the structural journey comes from
	 * [preparedEntryJourney], prepared by the wiring before the run. An unprepared factory does not
	 * degrade by computing it here: [PreparedEntryJourney.of] runs the reservation target query,
	 * which mutates navigation state confined to the simulation thread, and [createAgent] runs on
	 * the dispatcher thread while the simulation runs. The journey stays `null` — the serializer
	 * renders its fail-soft rule-only example — and the mis-wiring is logged at ERROR level.
	 */
	private fun describeTopology(
		context: DefaultSimulationContext,
		examples: WorkedExampleSource
	): StationTopology {
		val topology = StationTopologySerializer.describe(context)
		if (!examples.needsEntryJourney) return topology
		val prepared = preparedEntryJourney
		if (prepared == null) {
			logger.error {
				"KoogAgentFactory: a REVISED_STRUCTURAL factory was built without a prepared entry " +
					"journey — the Koin binding should have prepared it before the run " +
					"(PreparedEntryJourney.of). Rendering the rule-only worked example instead of " +
					"computing it here: the reservation target query must not run on the dispatcher thread"
			}
			return topology
		}
		return topology.copy(entryJourney = prepared.journey)
	}

	/**
	 * Records one coded in-turn tool rejection on the per-run recorder.
	 *
	 * Phase is [ActionPhase.REJECTED_BY_VALIDATOR] — the action never reached the applier, so it is
	 * a validator-stage rejection in every sense the snapshot distinguishes.
	 *
	 * `tickIndex` is the dispatch cycle the rejection happened in: the current cycle of [correlationCycles], the
	 * cycle the routing hand-off stamps on the decisions handed over now (Issue #1620), so the run JSON's
	 * `denials[]` orders a rejection between the commit refusals of the cycles around it and counts
	 * `repeat` across both stages correctly (Issue #1464, review I1). It is `0` only before the first
	 * cycle or outside a run (tests, tooling), never `-1`: the recorder treats `-1` as "the
	 * correlation map had no entry" and counts it in `unattributedApplies`, which is a statement about
	 * applied actions. A rejected call was never applied and never correlated, so borrowing that
	 * sentinel would corrupt an unrelated metric.
	 */
	private fun recordRejection(rejection: RecordedRejection) {
		val outcome =
			ActionOutcome(
				phase = ActionPhase.REJECTED_BY_VALIDATOR,
				denial = rejection.denial,
				authored =
					AuthoredAction(
						author = ActionAuthor.LLM,
						reason = "tool_rejected",
						decisionKind = rejection.toolName,
						tickIndex = correlationCycles.current()
					),
				subject = rejection.subject
			)
		runRecorderProvider()?.onActionOutcome(outcome)
		lastRefusalBoard?.onActionOutcome(outcome)
	}
}

/** What [KoogAgentFactory.assemble] fixed before the run (Issue #1637). */
private class AgentAssembly(
	val stationCapacity: Int,
	val tools: List<DomainTool>,
	val systemPrompt: String,
	val promptBudget: PromptBudget,
	val staticParts: Map<PromptPart, String>
)
