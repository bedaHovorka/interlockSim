/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.executor

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.model.PromptExecutorAPI
import ai.koog.prompt.executor.model.ResolvedModel
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.LLMChoice
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart

/**
 * A [PromptExecutor] decorator that removes the text parts of a reply that carries tool calls, before Koog's strategy
 * reads the reply (Issue #1830). `DefaultAgentService` puts it around the shared executor of an agent on the V2 tool
 * surface, in both tool-calling modes; an agent on V1 gets the shared executor itself.
 *
 * ## Why (the Koog edge order)
 *
 * In `singleRunStrategy` of Koog 1.5.0 the node that sends the tool results has the edge `onTextMessage` → finish
 * before the edge `onToolCalls` → run the tools, and the first matching edge is taken. `onTextMessage` matches any
 * reply with a [MessagePart.Text], a blank one too, and `OllamaClient` makes such a part of every non-empty `content`.
 * So a reply to a tool result that holds text and calls ends the cycle, and its calls are lost without a trace. The
 * first reply of a cycle is safe: its node has the two edges in the other order.
 *
 * ## What changes and what stays
 *
 * Only [MessagePart.Text] is removed, and only from a reply with a [MessagePart.Tool.Call]; every other reply is
 * returned as the same instance. A model that writes text beside every call now goes on until the agent's iteration
 * cap, as a model that only calls does. The removed text is also absent from the assistant messages of the cycle's
 * next requests, for the first reply too; this is accepted, because each cycle starts a new prompt and the calls and
 * their results stay. Koog 1.5.0 sends a reasoning part back as a line break (#1831), so the thinking does not replace
 * the text. `OllamaReplyObserver` and the prompt capture read the HTTP response below this class, as Ollama sent it.
 *
 * From `PromptExecutorAPI` this class inherits `close()`, which closes the [delegate] — the shared executor that
 * `OllamaSimpleExecutor` builds for many agents. No code closes a wrapper today; a future caller must not destroy
 * the shared executor for the other agents.
 *
 * Both overloads of `execute` and of `executeMultipleChoices` are covered. Streaming goes to [delegate] as it is: the
 * stock strategy never streams, and an agent that streams would need its own answer.
 *
 * @param delegate The real executor this one wraps.
 */
class ToolCallTextRemovingPromptExecutor(
	private val delegate: PromptExecutor
) : PromptExecutor(),
	PromptExecutorAPI by delegate {
	override suspend fun execute(
		prompt: Prompt,
		model: LLModel,
		tools: List<ToolDescriptor>
	): Message.Assistant = delegate.execute(prompt, model, tools).withoutTextBesideCalls()

	override suspend fun execute(
		prompt: Prompt,
		model: ResolvedModel,
		tools: List<ToolDescriptor>
	): Message.Assistant = delegate.execute(prompt, model, tools).withoutTextBesideCalls()

	override suspend fun executeMultipleChoices(
		prompt: Prompt,
		model: LLModel,
		tools: List<ToolDescriptor>
	): LLMChoice = delegate.executeMultipleChoices(prompt, model, tools).map { it.withoutTextBesideCalls() }

	override suspend fun executeMultipleChoices(
		prompt: Prompt,
		resolvedModel: ResolvedModel,
		tools: List<ToolDescriptor>
	): LLMChoice = delegate.executeMultipleChoices(prompt, resolvedModel, tools).map { it.withoutTextBesideCalls() }

	/** This reply without its text parts when it carries a tool call, else the same instance. */
	private fun Message.Assistant.withoutTextBesideCalls(): Message.Assistant =
		if (parts.any { it is MessagePart.Tool.Call } && parts.any { it is MessagePart.Text }) {
			copy(parts = parts.filterNot { it is MessagePart.Text })
		} else {
			this
		}
}
