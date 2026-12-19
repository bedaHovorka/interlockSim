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

import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Service for creating and managing Koog-based dispatch agents (SP1 skeleton, Issue #547).
 *
 * ## Responsibility
 *
 * [AgentService] bootstraps a Koog agent instance with:
 * 1. Domain tools (bridged from [DomainTool] to Koog's tool framework)
 * 2. LLM model configuration (Ollama endpoint, model name, temperature, etc.)
 * 3. System prompt and agent personality
 *
 * The service intentionally does NOT:
 * - Run the agent loop (that's [AgentLoopDriver]'s responsibility, SP0.10)
 * - Persist agent state or conversation history
 * - Handle multi-agent orchestration (future SP2+ feature)
 *
 * ## SP1 phasing
 *
 * - SP1.2 (this file): Service interface skeleton, tool registration pattern
 * - SP1.3 (#548): Koin DI integration, per-context agent bootstrapping
 * - SP1.4 (#549): Perception/actuator port wiring to tool implementations
 * - SP1.5 (#550): Ollama executor and model selection
 * - SP1.6 (#551): Full Koog tool definitions with JSON schemas and agent personality tuning
 *
 * @since Issue #547 (SP1.2 — Goal 10)
 */
interface AgentService {
	/**
	 * Create and configure a new Koog agent instance for railway dispatch.
	 *
	 * The agent is ready to execute decisions once created; the caller must wire it
	 * into [AgentLoopDriver] for the sense→decide→act loop.
	 *
	 * @param modelName Tool-capable Ollama model tag, e.g. "qwen2.5:7b-instruct",
	 *   "llama3.1:8b", "gemma3:4b" (per GOAL_10_SP3_1_LLM_MODEL_EVALUATION.md §3).
	 *   The bare "mistral" (Mistral 7B) and "llama2" (Llama 2) tags are NOT accepted —
	 *   they predate native function-calling and are rejected as dispatcher models.
	 * @param tools Domain tools this agent can invoke (e.g. perception/actuator port adapters)
	 * @param systemPrompt Optional system message to seed the agent's personality and
	 *   domain knowledge. Defaults to a reasonable railway dispatch prompt if not provided.
	 * @param cycleHistory Bounded record of previous cycles rendered into each per-cycle prompt
	 *   (#822 C5). Defaults to a disabled history, which is the pre-#847 stateless behaviour.
	 * @param outcomeFeed Optional source of previously-applied outcomes, rendered as the
	 *   "OUTCOMES OF YOUR PREVIOUS ACTIONS" block on every subsequent cycle (Issue #893, phase
	 *   beta, task B0). Defaults to `null`, which renders no block — the pre-task-B0 behaviour.
	 * @param stationCapacity The station's admission cap, stated in every cycle message
	 *   ("Active (approved) trains right now: n / cap"). [KoogAgentFactory] always passes the value
	 *   of the station it runs on (Issue #1155); the default, vyhybna's 2, serves only agents built
	 *   outside a run (tests, tooling), like the two defaults above.
	 * @param messageParts The cycle message's parts (Issue #1249): the prompt budget (Issue #1588, #1637), the V2
	 *   YOUR ROUTES block, and the V2 tool inputs it reads to name the `via` of an ambiguous NEXT SECTION (ruling D2
	 *   on #1639). The default is the default surface's budget, a block that flags nothing and no V2 inputs.
	 *
	 * @return A configured Koog agent, ready for dispatch decisions
	 *
	 * @since Issue #547 (SP1.2 — skeleton); full implementation in Issue #551 (SP1.6);
	 *   [cycleHistory] added in Issue #847 (SP2c.24); [outcomeFeed] added in Issue #893 (phase
	 *   beta, task B0)
	 */
	suspend fun createDispatchAgent(
		modelName: String,
		tools: List<DomainTool>,
		systemPrompt: String? = null,
		cycleHistory: CycleHistory = CycleHistory(capacity = 0),
		outcomeFeed: AppliedOutcomeFeed? = null,
		stationCapacity: Int = RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS,
		messageParts: CycleMessageParts = CycleMessageParts()
	): KoogDispatchAgent
}

/**
 * A Koog-based railway dispatch agent (SP1 skeleton, Issue #547).
 *
 * ## Responsibilities
 *
 * Represents a single agent instance capable of deciding dispatch actions:
 * - Analyzes a [DispatchObservation] (network state, train positions, signals)
 * - Invokes domain tools to query the network or propose actuations
 * - Returns a list of [DispatchDecision]s for the simulation applier
 *
 * ## Lifecycle
 *
 * 1. Created via [AgentService.createDispatchAgent]
 * 2. Passed to [AgentLoopDriver] via constructor injection
 * 3. [AgentLoopDriver] calls [decideAsync] in its DECIDE phase
 * 4. Results are posted to the arm's hand-off ([cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster]) for
 *    sim-thread application
 * 5. Issue #1072: callers invoke [close] when the run ends so the underlying Koog
 *    [ai.koog.agents.core.agent.AIAgent] (and its coroutine workers) do not outlive the run.
 *    The shared Ollama executor is deliberately **not** closed here — it outlives individual
 *    agents so a second run in the same JVM can still infer.
 *
 * A `fun interface`: [decideAsync] is the single abstract member, so SAM/lambda construction
 * stays valid. [close] keeps a default no-op body (Kotlin fun interfaces allow default-bodied
 * members), so stubs and mocks are unaffected.
 *
 * ## SP1 phasing
 *
 * - SP1.2 (this file): Agent interface skeleton
 * - SP1.6 (#551): Full Koog integration, LLM decision-making, tool invocation
 * - Issue #1072: [close] for end-of-run agent teardown
 *
 * @since Issue #547 (SP1.2 — Goal 10)
 */
fun interface KoogDispatchAgent {
	/**
	 * Asynchronously decide on dispatch actions given the current network observation.
	 *
	 * Called from [AgentLoopDriver.runCycle] during the DECIDE phase.
	 * Must be non-blocking and return quickly (agent driver thread, not kDisco).
	 *
	 * @param observation Current network state snapshot and train queue
	 * @return List of dispatch decisions (empty list = no action this cycle)
	 *
	 * @since Issue #547 (SP1.2 — skeleton); full implementation in Issue #551 (SP1.6)
	 */
	suspend fun decideAsync(observation: DispatchObservation): List<DispatchDecision>

	/**
	 * Release resources held by this agent instance (Issue #1072).
	 *
	 * Default is a no-op so test doubles and rule-based stubs stay unchanged. Production
	 * [KoogDispatchAgentImpl] calls the underlying Koog [ai.koog.agents.core.agent.AIAgent]'s
	 * own [ai.koog.utils.io.Closeable.close] directly — both are suspend, so no blocking bridge
	 * is needed here (Koog's `AIAgent` does not implement `java.lang.AutoCloseable`). The one
	 * unavoidable suspend→blocking bridge for this non-suspend-friendly lifecycle lives at
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter.releaseAgent], the
	 * single non-suspend boundary in the release chain (#1096 review round — keeping this
	 * method suspend avoids a second, nested bridge on the caller's rollback path). Idempotent;
	 * safe to call more than once. The shared Ollama executor is deliberately **not** closed
	 * here — it outlives individual agents so a second run in this same JVM can still infer.
	 */
	suspend fun close() {
		logger.trace { "KoogDispatchAgent.close(): default no-op (stub/mock implementation)" }
	}
}

// Re-export domain types for convenience (defined in :core)
typealias DispatchObservation = cz.vutbr.fit.interlockSim.sim.DispatchObservation
typealias DispatchDecision = cz.vutbr.fit.interlockSim.sim.DispatchDecision

/**
 * A [KoogDispatchAgent] whose failed cycle `KoogAgentPlanAdapter` does not run again (Issue #1632): the adapter's
 * bounded retry (Issue #1058) is for the tool-calling agent only. The JSON-plan agent declares it: its mode has no
 * repair call, so a failed answer is the cycle's silent ending and a second request must not run in the same cycle.
 * A marker on the seam, not a member with a default, so strict test doubles of [KoogDispatchAgent] stay unchanged.
 */
interface SingleAttemptDispatchAgent : KoogDispatchAgent
