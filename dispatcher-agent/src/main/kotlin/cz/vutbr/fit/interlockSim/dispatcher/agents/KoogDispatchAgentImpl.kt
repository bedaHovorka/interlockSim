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

import ai.koog.agents.core.agent.AIAgent
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real Koog-based railway dispatch agent.
 *
 * Wraps a Koog `AIAgent<String, String>` (built by [DefaultAgentService] via Koog's
 * `singleRunStrategy()` tool-calling loop: call the LLM, execute any requested tools, send tool
 * results back, repeat until the LLM replies with plain text).
 *
 * ## Where the actual dispatch decisions go
 *
 * Actuator [DomainTool]s (`RequestRouteTool`, `ReleaseRouteTool`, etc.) post
 * [HighLevelCommand]s directly to the arm's hand-off ([cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster])
 * as a side effect of their own
 * `execute()`, fire-and-forget, during [aiAgent]'s tool-calling loop. [decideAsync] therefore
 * always returns an empty list — that is the **normal, successful outcome**, not a sign the LLM
 * did nothing (see [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter], the only
 * place a non-empty/empty distinction is load-bearing, and it no longer treats empty as failure).
 *
 * @param aiAgent The real Koog agent, pre-wired with the Ollama executor, model, tool registry,
 *   and system prompt (topology + dispatcher persona) at construction time in
 *   [DefaultAgentService.createDispatchAgent].
 * @param cycleHistory Bounded record of the previous N cycles, rendered into the per-cycle prompt
 *   ahead of the current state (lost-in-the-middle ordering). Defaults to a disabled history,
 *   which reproduces the previously stateless-per-cycle behaviour.
 * @param outcomeFeed Optional source of [AppliedOutcome]s accumulated since the previous cycle,
 *   drained once per cycle message ([CycleMessageRenderer.render]) and rendered as the "OUTCOMES OF YOUR PREVIOUS
 *   ACTIONS" block. `null` (the default) renders no block at all. Before this feed existed, the
 *   channel it wraps had no production drainer at all: 173 `ALL_PATHS_BLOCKED` apply failures
 *   were invisible to the model, which kept re-emitting the same refused route.
 * @param stationCapacity Admission cap of the station this agent dispatches, stated on the
 *   "Active (approved) trains right now: n / cap" line of every cycle message. Issue #1155: it was
 *   vyhybna's [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS] on every station; production now
 *   passes the station's own value through [AgentService.createDispatchAgent], and the default
 *   remains only for agents built outside a run.
 */
class KoogDispatchAgentImpl(
	private val aiAgent: AIAgent<String, String>,
	private val cycleHistory: CycleHistory = CycleHistory(capacity = 0),
	private val outcomeFeed: AppliedOutcomeFeed? = null,
	private val stationCapacity: Int = RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS,
	/** Which tools the cycle message names (Issue #1588): on [ToolSurface.V2] a NEXT SECTION is a `set_route` target. */
	private val toolSurface: ToolSurface = ToolSurface.DEFAULT,
	/**
	 * The budgets the dynamic parts of the cycle message are cut to (Issue #1637): the train list and the outcome
	 * lines (from their end) and the history block (from its oldest end). A part within its budget renders byte for
	 * byte as before. Its [PromptBudget.surface] must be [toolSurface].
	 */
	private val promptBudget: PromptBudget = PromptBudget(toolSurface),
	/**
	 * The V2 YOUR ROUTES block (Issue #1249): the model profile's warning lead time (#1587) and the orphan sweeper's
	 * deadline source. V1 never renders it.
	 */
	private val yourRoutes: YourRoutesBlock = YourRoutesBlock(),
	/**
	 * What the V2 tools pre-check against (ruling D2 on #1639): on [ToolSurface.V2] a NEXT SECTION whose target more
	 * than one route reaches names the resolver's route as `via` ([V2NextHopVia]); `null` offers no `via`.
	 */
	private val v2Inputs: V2ToolInputs? = null,
	/** The system prompt the [aiAgent] was built with, for the diagnostic capture (Issue #1727). */
	private val systemPrompt: String? = null,
	/** Whether the cycle message is the one of [PromptVariant.V2_REAL_CALLS] (Issue #1804). */
	asksForRealToolCalls: Boolean = false
) : KoogDispatchAgent {
	companion object {
		private val logger = KotlinLogging.logger {}
	}

	init {
		require(promptBudget.surface == toolSurface) {
			"promptBudget.surface ${promptBudget.surface} must equal toolSurface $toolSurface"
		}
	}

	/** The cycle message (Issue #1632: shared with the JSON-plan mode). */
	private val renderer =
		CycleMessageRenderer(
			cycleHistory,
			outcomeFeed,
			stationCapacity,
			toolSurface,
			promptBudget,
			yourRoutes,
			v2Inputs = v2Inputs,
			asksForRealToolCalls = asksForRealToolCalls
		)

	/** Set once by [close]; guards that the Koog close is called at most once per instance. */
	private val closed = AtomicBoolean(false)

	/**
	 * The built Koog agent, exposed `internal` for the build-contract test to reflect on its
	 * strategy + [ai.koog.agents.core.agent.config.AIAgentConfig] without driving a live LLM run.
	 * Production code must not reach past [decideAsync]; this getter is a test-only seam, not a
	 * public API.
	 */
	internal val builtAgent: AIAgent<String, String> get() = aiAgent

	override suspend fun decideAsync(observation: DispatchObservation): List<HighLevelCommand> {
		val context = currentCoroutineContext()
		val userPrompt = renderer.render(observation, context[CyclePromptCuts])
		context[PromptCapture.CycleCapture]?.let { capture ->
			systemPrompt?.let(capture::recordSystem)
			capture.recordMessage(userPrompt)
		}
		val finalText = aiAgent.run(userPrompt)
		logger.debug {
			"KoogDispatchAgentImpl.decideAsync: simTime=${observation.snapshot.simTime}, " +
				"agent finished (reply length=${finalText.length}); any actuation already happened " +
				"as tool-call side effects during this call"
		}
		return emptyList()
	}

	/**
	 * Close the underlying Koog [AIAgent] through its suspend [ai.koog.utils.io.Closeable.close]
	 * (Issue #1072).
	 *
	 * Koog's `AIAgent` does NOT implement `java.lang.AutoCloseable` — an earlier draft cast to
	 * `AutoCloseable`, which is always null in production, making the whole close a silent no-op
	 * (the #1096 review's finding 1). This override stays suspend (#1096 review round) so it can
	 * call [aiAgent]'s suspend close directly, with no blocking bridge here — a `runBlocking` at
	 * this layer would nest inside whatever suspend/mutex context the caller is already in (e.g.
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter]'s create path), a real
	 * starvation/deadlock surface under dispatcher pressure. The one unavoidable bridge lives at
	 * that adapter's `releaseAgent`, the actual non-suspend boundary. Idempotent via [closed];
	 * best-effort: failures are logged and swallowed so end-of-run cleanup cannot break the Frame
	 * STOPPED path. Does **not** close the shared [OllamaSimpleExecutor] — that singleton
	 * outlives individual agents so a second run in the same JVM can still infer.
	 */
	override suspend fun close() {
		if (!closed.compareAndSet(false, true)) return
		try {
			logger.debug { "Closing Koog AIAgent after dispatcher run" }
			aiAgent.close()
		} catch (e: InterruptedException) {
			Thread.currentThread().interrupt()
			logger.warn(e) { "Interrupted while closing Koog AIAgent" }
		} catch (e: Exception) {
			logger.warn(e) { "Exception closing Koog AIAgent" }
		}
	}
}
