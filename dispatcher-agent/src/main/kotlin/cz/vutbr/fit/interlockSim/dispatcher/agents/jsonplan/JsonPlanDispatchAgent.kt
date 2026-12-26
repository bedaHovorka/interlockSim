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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageRenderer
import cz.vutbr.fit.interlockSim.dispatcher.agents.CyclePromptCuts
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptCapture
import cz.vutbr.fit.interlockSim.dispatcher.agents.SingleAttemptDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.EMERGENCY_PARAM
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaReplyObserver
import cz.vutbr.fit.interlockSim.dispatcher.executor.SeededOllamaJsonClient
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

/**
 * The DISPATCHER of the JSON-plan mode (Issue #1632, `ToolMode.JSON_PLAN`): the model thinks once and answers one JSON
 * action list per cycle, through Ollama's `format`, never with `tools`. It is the seeded path of owner ruling R8: every
 * request carries the run's sampling [seed] in `options`, so the same message can be answered again with the same seed.
 *
 * It sits behind the same seam as the tool-calling agent ([KoogDispatchAgent], driven by `KoogAgentPlanAdapter`), so
 * the adapter keeps every cycle ending (deadline, breaker, the emergency mark, the skipped-trains note) with no
 * mode branch; `JsonPlanAgentService` builds it where the tool-calling mode builds `KoogDispatchAgentImpl`. It is a
 * [SingleAttemptDispatchAgent]: the adapter's bounded retry of a failed cycle never runs a second request here.
 *
 * ## One cycle
 *
 * - One `/api/chat` call ([SeededOllamaJsonClient.chat]) with the system prompt, the cycle message ([renderer], led by
 *   the results of the previous answer) and `format` = [JsonPlanSchema] over [tools], derived from the same surface as
 *   the tools of the tool-calling mode. The reply's facts go to the cycle's [OllamaCycleReplies], as
 *   `OllamaReplyObserver` records them on the tool-calling path.
 * - A reply cut by `num_predict` (`done_reason=length`) acts on nothing: the adapter reports the cut
 *   (`THINKING_TRUNCATED`). An unparseable answer ([JsonPlanAnswer.parse]) throws, so the adapter names it
 *   `PARSE_ERROR`; an empty action list acts on nothing and the adapter names it (`NO_TOOL_CALL` on a busy station).
 *   There is no repair call.
 * - Otherwise each action runs its tool, so it takes the tool-calling mode's path after parsing: the V2 tool's
 *   pre-check, then a `HighLevelCommand` with author `LLM` to the hand-off within the per-cycle cap, or the emergency
 *   channel. An `emergency` cancel runs first, before the other actions are handed off (ADR part 2 §2.6); the others
 *   keep their answer order.
 * - The tools' results reach the model in the next cycle message (no tool loop inside a cycle): one line per action
 *   under [RESULTS_HEADER], ahead of the message; the outcomes at the drain come as on the tool-calling path. A cycle
 *   that ends without a parsed answer (timeout, transport fault, cut, unparseable) keeps them for the next message.
 *
 * [decideAsync] always returns an empty list: the commands went to the hand-off through the tools, exactly as on the
 * tool-calling path.
 *
 * @param config the endpoint, the derived tag, temperature, `num_ctx` and `think` of the run's profile
 * @param tools the surface's tools (V2), as instrumented by `KoogAgentFactory`
 * @param systemPrompt the system message, with the JSON-plan answer text and tool list
 *   ([JsonPlanAgentService.answerText])
 * @param renderer the cycle message, with the JSON-plan closing line
 * @param seed the run's sampling seed, sent as `options.seed`
 * @param maxActions the per-cycle action cap: the schema's `maxItems`
 */
class JsonPlanDispatchAgent(
	private val config: OllamaExecutorConfig,
	private val tools: List<DomainTool>,
	private val systemPrompt: String,
	private val renderer: CycleMessageRenderer,
	private val seed: Long,
	maxActions: Int
) : SingleAttemptDispatchAgent {
	companion object {
		private val logger = KotlinLogging.logger {}

		/** The header of the previous answer's results in the cycle message. */
		const val RESULTS_HEADER: String = "RESULTS OF YOUR LAST ANSWER:"

		/** The `cancel_route` tool, whose `emergency` action runs first. */
		private const val CANCEL_ROUTE = "cancel_route"
	}

	/** The `format` of every request: one source with the tools. */
	private val schema: JsonObject = JsonPlanSchema.of(tools, maxActions)

	/** The result lines of the last answer that acted, shown in each cycle message until the next answer is parsed. */
	@Volatile
	private var pendingResults: List<String> = emptyList()

	override suspend fun decideAsync(observation: DispatchObservation): List<HighLevelCommand> {
		val context = currentCoroutineContext()
		// The previous answer's results stay pending until a new answer replaces them: a timeout, a transport fault, a
		// cut or an unparseable answer shows them again in the next message.
		val message = resultsBlock() + renderer.render(observation, context[CyclePromptCuts])
		val replies = context[OllamaCycleReplies]
		val capture = context[PromptCapture.CycleCapture]
		capture?.recordSystem(systemPrompt)
		capture?.recordMessage(message)
		val reply =
			try {
				SeededOllamaJsonClient.chat(config, systemPrompt, message, schema, seed)
			} catch (e: SerializationException) {
				// The body was no Ollama reply: a transport fault, not the model's answer (Issue #1635).
				replies?.recordMalformed()
				throw e
			}
		capture?.recordReply(reply.content, reply.thinking)
		replies?.record(reply.doneReason, reply.evalCount, reply.thinking.length, reply.content.length, reply.promptEvalCount)
		if (reply.doneReason == OllamaReplyObserver.DONE_REASON_LENGTH) {
			logger.debug {
				"JsonPlanDispatchAgent: the answer was cut by num_predict; nothing acts " +
					"(simTime=${observation.snapshot.simTime})"
			}
			return emptyList()
		}
		val answer = JsonPlanAnswer.parse(reply.content, tools)
		val emergencyFirst = answer.actions.sortedBy { if (isEmergency(it)) 0 else 1 }
		val results =
			emergencyFirst.associateWith { action ->
				val result = action.tool.execute(action.args)
				val text = textOf(result)
				capture?.recordToolResult(action.tool.name, action.args, text, result is ToolResult.Success)
				text
			}
		pendingResults = answer.actions.map { "- ${callOf(it)}: ${results.getValue(it)}" }
		logger.debug {
			"JsonPlanDispatchAgent: ${answer.actions.size} action(s) carried out (simTime=${observation.snapshot.simTime})"
		}
		return emptyList()
	}

	private fun resultsBlock(): String =
		if (pendingResults.isEmpty()) "" else (listOf(RESULTS_HEADER) + pendingResults).joinToString("\n", postfix = "\n")

	private fun isEmergency(action: JsonPlanAnswer.Action): Boolean =
		action.tool.name == CANCEL_ROUTE && action.args[EMERGENCY_PARAM] == true

	/** The call as the outcome lines show it (`CommandOutcomeText.callOf`): the tool and its argument values. */
	private fun callOf(action: JsonPlanAnswer.Action): String =
		action.tool.parameters
			.mapNotNull { parameter ->
				val value = action.args[parameter.name] ?: return@mapNotNull null
				when {
					parameter.type != DomainToolParameterType.Boolean -> value.toString()
					value == true -> parameter.name
					else -> null
				}
			}.joinToString(", ", prefix = "${action.tool.name}(", postfix = ")")

	private fun textOf(result: ToolResult): String =
		when (result) {
			is ToolResult.Success -> result.data.toString()
			is ToolResult.Error -> result.message
		}
}
