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
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.ollama.client.OllamaParams
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelFactory
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaSimpleExecutor
import cz.vutbr.fit.interlockSim.dispatcher.executor.ToolCallTextRemovingPromptExecutor
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Real [AgentService] implementation wiring the Koog LLM tool-calling runtime to a local Ollama
 * model (SP2b.9, Issue #566).
 *
 * ## History
 *
 * Earlier phases (SP1.2–SP1.7, Issues #547–#774) built the pieces this class now wires together:
 * [DomainTool] implementations, [ai.koog.agents.core.tools.ToolRegistry] assembly via
 * [KoogToolAdapter], and the [OllamaSimpleExecutor]/[OllamaExecutorConfig] Ollama backend — but no
 * production code ever called [OllamaSimpleExecutor.getExecutor] or constructed a real Koog
 * `AIAgent`. [createDispatchAgent] closes that gap: it builds a real
 * `ai.koog.agents.core.agent.AIAgent<String, String>` (Koog's `singleRunStrategy()` tool-calling
 * loop) and wraps it in [KoogDispatchAgentImpl].
 *
 * @property ollamaExecutor Shared Koin-singleton Ollama [ai.koog.prompt.executor.model.PromptExecutor]
 *   provider (heavyweight, lazily initialized on first [OllamaSimpleExecutor.getExecutor] call).
 * @property ollamaConfig Shared Koin-singleton model/inference configuration (model name,
 *   temperature, `maxAgentIterations`, `contextWindowTokens`).
 *
 * @since Issue #547 (SP1.2 — Goal 10 skeleton); real Koog wiring added in Issue #566 (SP2b.9)
 */
class DefaultAgentService(
	private val ollamaExecutor: OllamaSimpleExecutor,
	private val ollamaConfig: OllamaExecutorConfig
) : AgentService {
	companion object {
		private val logger = KotlinLogging.logger {}

		/** The prompt id Koog's `AIAgent(llmModel = …)` overload gives its prompt. */
		private const val PROMPT_ID = "chat"
	}

	override suspend fun createDispatchAgent(
		modelName: String,
		tools: List<DomainTool>,
		systemPrompt: String?,
		cycleHistory: CycleHistory,
		outcomeFeed: AppliedOutcomeFeed?,
		stationCapacity: Int,
		messageParts: CycleMessageParts
	): KoogDispatchAgent {
		logger.debug {
			"DefaultAgentService.createDispatchAgent: modelName=$modelName, tools=${tools.size}, " +
				"systemPrompt=${systemPrompt != null} (SP2b.9 real Koog wiring)"
		}

		val toolRegistry = ToolRegistry { tools(tools.map { KoogToolAdapter(it) }) }
		val model = OllamaModelFactory.toolCapableModel(modelName, ollamaConfig.contextWindowTokens)

		// Issue #1587: the config Koog's own AIAgent(llmModel = …) overload builds (prompt "chat", the system
		// prompt, the temperature, the iteration cap), with OllamaParams so the profile's `think` reaches the
		// request; `think = null` sends no key, so a request of the default profile is unchanged.
		val agentConfig =
			AIAgentConfig(
				prompt =
					prompt(PROMPT_ID, OllamaParams(temperature = ollamaConfig.temperature.toDouble(), think = ollamaConfig.think)) {
						systemPrompt?.let { system(it) }
					},
				model = model,
				maxAgentIterations = ollamaConfig.maxAgentIterations
			)
		val aiAgent =
			AIAgent(
				promptExecutor = promptExecutorFor(messageParts.promptBudget.surface),
				agentConfig = agentConfig,
				toolRegistry = toolRegistry
			)

		logger.debug { "DefaultAgentService: created AIAgent with ${tools.size} Koog-wrapped tools" }
		return KoogDispatchAgentImpl(
			aiAgent,
			cycleHistory,
			outcomeFeed,
			stationCapacity,
			messageParts.promptBudget.surface,
			messageParts.promptBudget,
			messageParts.yourRoutes,
			messageParts.v2Inputs,
			systemPrompt,
			messageParts.asksForRealToolCalls
		)
	}

	/**
	 * The shared executor, on [ToolSurface.V2] behind [ToolCallTextRemovingPromptExecutor], so a call that comes beside
	 * text in a reply to a tool result is run (Issue #1830). The choice is made here because the surface belongs to
	 * the agent, while the shared executor and its config know only the model. V1 keeps the behaviour it was measured
	 * with.
	 */
	private fun promptExecutorFor(surface: ToolSurface): PromptExecutor {
		val shared = ollamaExecutor.getExecutor()
		return when (surface) {
			ToolSurface.V1 -> shared
			ToolSurface.V2 -> ToolCallTextRemovingPromptExecutor(shared)
		}
	}
}
