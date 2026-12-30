/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan

import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.AgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageParts
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageRenderer
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig

/**
 * The [AgentService] of the JSON-plan mode (Issue #1632): builds a [JsonPlanDispatchAgent] where the tool-calling
 * mode's `DefaultAgentService` builds a Koog `AIAgent`. `KoogAgentFactory` hands it the same assembled tools, system
 * prompt, history, outcome feed and cycle-message parts; this service adds the answer format and the tool list to the
 * system prompt ([answerText]) and the JSON-plan closing line to the cycle message. Selected per run by the profile's
 * tool mode ([agentServiceFor], in the scoped `KoogAgentFactory` binding of `DispatcherAgentModule`).
 *
 * @param config the run's executor configuration (the profile's tag, temperature, `num_ctx`, `think`, timeout)
 * @param seed the run's sampling seed (`DispatcherRunConfig.samplingSeed`)
 * @param maxActions the profile's per-cycle action cap
 */
class JsonPlanAgentService(
	private val config: OllamaExecutorConfig,
	val seed: Long,
	private val maxActions: Int
) : AgentService {
	companion object {
		/** The last line of a JSON-plan cycle message. */
		const val CLOSING_LINE: String =
			"Answer now with one JSON object: a short reason and this tick's actions; an empty actions list does nothing."

		/**
		 * The answer format, appended to the surface's system prompt: in this mode "call a tool" means "list it as an
		 * action", and the answer ends the tick. Ruling 4 of #1632: `format` constrains the decoding but is not shown
		 * to the model, so the text names every tool with its arguments (one line per tool, [toolLine]), built from
		 * the same [tools] the schema is built from ([JsonPlanSchema.of]), so the two cannot drift; and it maps the
		 * surface prompt's plain-text sentence and its `no_op` step onto the answer.
		 */
		fun answerText(
			maxActions: Int,
			tools: List<DomainTool>
		): String =
			buildString {
				appendLine(
					"ANSWER FORMAT: in this run you make no tool calls. You answer every tick with one JSON object " +
						"{\"reason\": \"...\", \"actions\": [...]}. Each action is one of the tools below, written " +
						"as {\"action\": \"<tool>\"} with that tool's arguments beside it, for example " +
						"{\"action\": \"set_route\", \"train\": \"<train>\", \"target\": \"<target>\"}. Where the " +
						"steps above say call a tool, list it as an action; list at most $maxActions actions. They are " +
						"carried out in your order after the answer, a cancel_route with emergency true first; their " +
						"results and outcomes come in the next cycle message."
				)
				appendLine(
					"Your answer ends the tick: the short plain-text sentence the steps above ask for is your reason, " +
						"and call no_op once means an actions list of just no_op, or an empty actions list."
				)
				appendLine("The tools (an argument with ? may be left out):")
				tools.forEach { appendLine(toolLine(it)) }
			}.trimEnd('\n')

		/** One tool's line: `- name(arg, opt?): description Arguments: arg: meaning; opt: meaning.` */
		private fun toolLine(tool: DomainTool): String {
			val signature =
				tool.parameters.joinToString(", ", prefix = "${tool.name}(", postfix = ")") {
					if (it.required) it.name else "${it.name}?"
				}
			val arguments =
				if (tool.parameters.isEmpty()) {
					""
				} else {
					" Arguments: " + tool.parameters.joinToString("; ") { "${it.name}: ${it.description}" } + "."
				}
			return "- $signature: ${tool.description}$arguments"
		}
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
		require(!messageParts.asksForRealToolCalls) {
			"A cycle message that asks for real tool calls has no JSON-plan form"
		}
		return JsonPlanDispatchAgent(
			config = config.copy(modelName = modelName),
			tools = tools,
			systemPrompt = listOfNotNull(systemPrompt, answerText(maxActions, tools)).joinToString("\n\n"),
			renderer =
				CycleMessageRenderer(
					cycleHistory = cycleHistory,
					outcomeFeed = outcomeFeed,
					stationCapacity = stationCapacity,
					toolSurface = messageParts.promptBudget.surface,
					promptBudget = messageParts.promptBudget,
					yourRoutes = messageParts.yourRoutes,
					closingLine = CLOSING_LINE,
					v2Inputs = messageParts.v2Inputs
				),
			seed = seed,
			maxActions = maxActions
		)
	}
}

/**
 * The agent service of a run on [profile] (Issue #1632): the shared tool-calling service [toolCalling] for both
 * tool-call modes ([ToolMode.INLINED_TOOL_CALLS], and [ToolMode.NATIVE_TOOL_RESULTS] of Issue #1638, whose transport
 * the executor picks), a [JsonPlanAgentService] with the run's [seed] for [ToolMode.JSON_PLAN].
 */
fun agentServiceFor(
	profile: DispatcherModelProfile,
	config: OllamaExecutorConfig,
	seed: Long,
	toolCalling: () -> AgentService
): AgentService =
	when (profile.toolMode) {
		ToolMode.INLINED_TOOL_CALLS, ToolMode.NATIVE_TOOL_RESULTS -> toolCalling()
		ToolMode.JSON_PLAN -> JsonPlanAgentService(config, seed, profile.maxActionsPerTick)
	}
