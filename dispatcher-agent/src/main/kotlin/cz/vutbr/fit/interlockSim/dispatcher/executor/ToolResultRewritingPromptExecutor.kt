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
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.model.PromptExecutorAPI
import ai.koog.prompt.executor.model.ResolvedModel
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.LLMChoice
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.Flow

/**
 * A [PromptExecutor] decorator that rewrites the tool results of every prompt before [delegate] sends it: the shared
 * shell of the tool modes' transports (Issue #1638). [ToolResultInliningPromptExecutor] folds each result into user
 * text; [NativeToolResultPromptExecutor] keeps it a `role=tool` message and names the tool in its content.
 *
 * Every member that does not carry a prompt (`models()`, `resolveModel`, the JSON schema generators, `close()`)
 * reaches [delegate] through `PromptExecutorAPI by delegate`. The members that carry one are overridden here and hand
 * [delegate] the rewritten prompt: the four [LLModel] overloads and, explicitly, the four [ResolvedModel] overloads.
 * Those last four are interface defaults, so `by delegate` alone would forward them straight to [delegate] and past
 * the rewrite; Koog's agent calls exactly those, so leaving one out sends the raw tool results to the model.
 *
 * @property delegate The real executor this one wraps; receives the rewritten [Prompt].
 */
abstract class ToolResultRewritingPromptExecutor(
	private val delegate: PromptExecutor
) : PromptExecutor(),
	PromptExecutorAPI by delegate {
	/** [userMessage], which carries at least one [MessagePart.Tool.Result], with its tool results rewritten. */
	protected abstract fun rewrite(userMessage: Message.User): Message.User

	override suspend fun execute(
		prompt: Prompt,
		model: LLModel,
		tools: List<ToolDescriptor>
	): Message.Assistant = delegate.execute(rewritten(prompt), model, tools)

	override fun executeStreaming(
		prompt: Prompt,
		model: LLModel,
		tools: List<ToolDescriptor>
	): Flow<StreamFrame> = delegate.executeStreaming(rewritten(prompt), model, tools)

	override suspend fun executeMultipleChoices(
		prompt: Prompt,
		model: LLModel,
		tools: List<ToolDescriptor>
	): LLMChoice = delegate.executeMultipleChoices(rewritten(prompt), model, tools)

	override suspend fun moderate(
		prompt: Prompt,
		model: LLModel
	): ModerationResult = delegate.moderate(rewritten(prompt), model)

	override suspend fun execute(
		prompt: Prompt,
		model: ResolvedModel,
		tools: List<ToolDescriptor>
	): Message.Assistant = delegate.execute(rewritten(prompt), model, tools)

	override fun executeStreaming(
		prompt: Prompt,
		resolvedModel: ResolvedModel,
		tools: List<ToolDescriptor>
	): Flow<StreamFrame> = delegate.executeStreaming(rewritten(prompt), resolvedModel, tools)

	override suspend fun executeMultipleChoices(
		prompt: Prompt,
		resolvedModel: ResolvedModel,
		tools: List<ToolDescriptor>
	): LLMChoice = delegate.executeMultipleChoices(rewritten(prompt), resolvedModel, tools)

	override suspend fun moderate(
		prompt: Prompt,
		model: ResolvedModel
	): ModerationResult = delegate.moderate(rewritten(prompt), model)

	/** [prompt] with every user message's tool results rewritten, or the same instance when it carries none. */
	private fun rewritten(prompt: Prompt): Prompt {
		val needsRewrite = prompt.messages.any { it is Message.User && it.carriesToolResults() }
		return if (needsRewrite) {
			prompt.copy(
				messages =
					prompt.messages.map {
						if (it is Message.User &&
							it.carriesToolResults()
						) {
							rewrite(it)
						} else {
							it
						}
					}
			)
		} else {
			prompt
		}
	}

	private fun Message.User.carriesToolResults(): Boolean = parts.any { it is MessagePart.Tool.Result }
}

/**
 * The text both transports give the model for a tool result: the tool's name, whether it failed, and its output.
 * Ollama's message DTO carries no `tool_name` and no `is_error` field, so this text is the only place they reach the
 * model in either tool mode.
 */
internal fun MessagePart.Tool.Result.renderedToolResult(): String =
	if (isError) {
		"Tool $tool returned an error: $output"
	} else {
		"Tool $tool returned: $output"
	}
