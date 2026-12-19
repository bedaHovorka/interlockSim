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
import ai.koog.prompt.executor.model.ResolvedModel
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.LLMChoice
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 * Unit tests for [NativeToolResultPromptExecutor] (Issue #1638, SP11.7): each tool result stays a
 * [MessagePart.Tool.Result], so Koog sends it as an Ollama `role=tool` message, and its output carries the same text
 * the inlined transport writes (the tool name and whether it failed), which the `role=tool` message has no field for.
 */
@DisplayName("NativeToolResultPromptExecutor keeps tool results as role=tool and names the tool in their content")
class NativeToolResultPromptExecutorTest {
	private class CapturingExecutor : PromptExecutor() {
		var capturedPrompt: Prompt? = null
			private set

		override suspend fun execute(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): Message.Assistant {
			capturedPrompt = prompt
			return Message.Assistant(content = "ok", metaInfo = ResponseMetaInfo(Instant.DISTANT_PAST))
		}

		override fun executeStreaming(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): Flow<StreamFrame> {
			capturedPrompt = prompt
			return emptyFlow()
		}

		override suspend fun moderate(
			prompt: Prompt,
			model: LLModel
		): ModerationResult = throw UnsupportedOperationException("not used by these tests")

		override fun close() = Unit
	}

	/**
	 * A delegate shaped like Koog 1.1.1's `MultiLLMPromptExecutor`: the [ResolvedModel] overloads are the real calls,
	 * and the [LLModel] overloads only forward to them. Koog's agent calls the [ResolvedModel] overloads, which are
	 * interface defaults: `PromptExecutorAPI by delegate` would forward them straight here and skip the rewrite, so the
	 * wrapper overrides all four explicitly, and each one captures the prompt it receives. [models] and [close] record
	 * that the wrapper forwarded them through the delegation.
	 */
	private class ResolvedModelCapturingExecutor : PromptExecutor() {
		var capturedPrompt: Prompt? = null
			private set
		var closed = false
			private set

		override suspend fun execute(
			prompt: Prompt,
			model: ResolvedModel,
			tools: List<ToolDescriptor>
		): Message.Assistant {
			capturedPrompt = prompt
			return Message.Assistant(content = "ok", metaInfo = ResponseMetaInfo(Instant.DISTANT_PAST))
		}

		override suspend fun executeMultipleChoices(
			prompt: Prompt,
			resolvedModel: ResolvedModel,
			tools: List<ToolDescriptor>
		): LLMChoice = listOf(execute(prompt, resolvedModel, tools))

		override fun executeStreaming(
			prompt: Prompt,
			resolvedModel: ResolvedModel,
			tools: List<ToolDescriptor>
		): Flow<StreamFrame> {
			capturedPrompt = prompt
			return emptyFlow()
		}

		override suspend fun moderate(
			prompt: Prompt,
			model: ResolvedModel
		): ModerationResult {
			capturedPrompt = prompt
			return ModerationResult(false, emptyMap())
		}

		override suspend fun execute(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): Message.Assistant = execute(prompt, ResolvedModel(model), tools)

		override suspend fun executeMultipleChoices(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): LLMChoice = executeMultipleChoices(prompt, ResolvedModel(model), tools)

		override fun executeStreaming(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): Flow<StreamFrame> = executeStreaming(prompt, ResolvedModel(model), tools)

		override suspend fun moderate(
			prompt: Prompt,
			model: LLModel
		): ModerationResult = moderate(prompt, ResolvedModel(model))

		override suspend fun models(): List<LLModel> = listOf(DELEGATE_MODEL)

		override fun close() {
			closed = true
		}
	}

	private val model = LLModel(provider = LLMProvider.Ollama, id = "test-model", capabilities = emptyList())

	private fun userWith(vararg parts: MessagePart.RequestPart): Message.User =
		Message.User(parts = parts.toList(), metaInfo = RequestMetaInfo.Empty)

	private fun forward(prompt: Prompt): Prompt {
		val delegate = CapturingExecutor()
		runBlocking { NativeToolResultPromptExecutor(delegate).execute(prompt, model, emptyList()) }
		return checkNotNull(delegate.capturedPrompt) { "delegate was never called" }
	}

	private fun forward(vararg messages: Message): Prompt = forward(Prompt(messages = messages.toList(), id = "test"))

	@Test
	fun `a tool result stays a tool result whose output names the tool and the error`() {
		val rewritten =
			forward(
				userWith(MessagePart.Tool.Result(id = "c1", tool = "set_route", output = "Unknown 'k1'", isError = true))
			)

		val result =
			rewritten.messages
				.single()
				.parts
				.single() as MessagePart.Tool.Result
		assertThat(result.output).isEqualTo("Tool set_route returned an error: Unknown 'k1'")
		assertThat(result.tool).isEqualTo("set_route")
		assertThat(result.id).isEqualTo("c1")
		assertThat(result.isError).isEqualTo(true)
	}

	@Test
	fun `a successful result is named and not flagged, in the order of the parts`() {
		val rewritten =
			forward(
				userWith(
					MessagePart.Text("note"),
					MessagePart.Tool.Result(tool = "no_op", output = "emitted no_op"),
					MessagePart.Tool.Result(tool = "approve_train", output = "emitted approve_train")
				)
			)

		val parts = rewritten.messages.single().parts
		assertThat(parts.map { (it as? MessagePart.Tool.Result)?.output ?: (it as MessagePart.Text).text })
			.containsExactly("note", "Tool no_op returned: emitted no_op", "Tool approve_train returned: emitted approve_train")
	}

	@Test
	fun `the content is the text the inlined transport writes`() {
		val result = MessagePart.Tool.Result(tool = "set_route", output = "denied", isError = true)
		val inlined =
			Message.User(
				parts = listOf(MessagePart.Text(result.renderedToolResult())),
				metaInfo = RequestMetaInfo.Empty
			)

		val native =
			forward(userWith(result))
				.messages
				.single()
				.parts
				.single() as MessagePart.Tool.Result

		assertThat(native.output).isEqualTo(inlined.textContent())
	}

	@Test
	fun `a prompt without tool results is forwarded as the same instance`() {
		val prompt =
			Prompt(
				messages =
					listOf(
						Message.System(content = "You are a dispatcher.", metaInfo = RequestMetaInfo.Empty),
						Message.User(content = "Cycle 7", metaInfo = RequestMetaInfo.Empty)
					),
				id = "test"
			)

		assertThat(forward(prompt)).isSameInstanceAs(prompt)
	}

	private fun forwardOnResolvedModel(
		prompt: Prompt,
		call: suspend (NativeToolResultPromptExecutor) -> Unit
	): Prompt {
		val delegate = ResolvedModelCapturingExecutor()
		runBlocking { call(NativeToolResultPromptExecutor(delegate)) }
		return checkNotNull(delegate.capturedPrompt) { "delegate was never called" }
	}

	private val toolResultPrompt =
		Prompt(
			messages = listOf(userWith(MessagePart.Tool.Result(id = "c1", tool = "set_route", output = "RAW"))),
			id = "test"
		)

	private fun outputOf(prompt: Prompt): String =
		(
			prompt.messages
				.single()
				.parts
				.single() as MessagePart.Tool.Result
		).output

	@Test
	fun `execute on the ResolvedModel path Koog's agent calls hands the delegate the rewritten result`() {
		val seen =
			forwardOnResolvedModel(toolResultPrompt) { it.execute(toolResultPrompt, ResolvedModel(model), emptyList()) }

		assertThat(outputOf(seen)).isEqualTo("Tool set_route returned: RAW")
	}

	@Test
	fun `executeMultipleChoices on the ResolvedModel path hands the delegate the rewritten result`() {
		val seen =
			forwardOnResolvedModel(toolResultPrompt) {
				it.executeMultipleChoices(toolResultPrompt, ResolvedModel(model), emptyList())
			}

		assertThat(outputOf(seen)).isEqualTo("Tool set_route returned: RAW")
	}

	@Test
	fun `executeStreaming on the ResolvedModel path hands the delegate the rewritten result`() {
		val seen =
			forwardOnResolvedModel(toolResultPrompt) {
				it.executeStreaming(toolResultPrompt, ResolvedModel(model), emptyList())
			}

		assertThat(outputOf(seen)).isEqualTo("Tool set_route returned: RAW")
	}

	@Test
	fun `moderate on the ResolvedModel path hands the delegate the rewritten result`() {
		val seen = forwardOnResolvedModel(toolResultPrompt) { it.moderate(toolResultPrompt, ResolvedModel(model)) }

		assertThat(outputOf(seen)).isEqualTo("Tool set_route returned: RAW")
	}

	@Test
	fun `models and close reach the delegate through the delegation`() {
		val delegate = ResolvedModelCapturingExecutor()
		val executor = NativeToolResultPromptExecutor(delegate)

		assertThat(runBlocking { executor.models() }).containsExactly(DELEGATE_MODEL)
		executor.close()
		assertThat(delegate.closed).isTrue()
	}

	private companion object {
		val DELEGATE_MODEL = LLModel(provider = LLMProvider.Ollama, id = "delegate-model", capabilities = emptyList())
	}
}
