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
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 * Unit tests of [ToolCallTextRemovingPromptExecutor] (Issue #1830). `TextAndToolCallReplyTest` shows the effect on
 * Koog's strategy; here every overload is checked against a scripted delegate.
 */
class ToolCallTextRemovingPromptExecutorTest {
	/** Answers every call with [reply], one instance per overload family. */
	private class ScriptedExecutor(
		private val reply: Message.Assistant
	) : PromptExecutor() {
		val frames: Flow<StreamFrame> = emptyFlow()
		var closed = false
			private set

		override suspend fun execute(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): Message.Assistant = reply

		override suspend fun execute(
			prompt: Prompt,
			model: ResolvedModel,
			tools: List<ToolDescriptor>
		): Message.Assistant = reply

		override suspend fun executeMultipleChoices(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): LLMChoice = listOf(reply, reply)

		override suspend fun executeMultipleChoices(
			prompt: Prompt,
			resolvedModel: ResolvedModel,
			tools: List<ToolDescriptor>
		): LLMChoice = listOf(reply, reply)

		override fun executeStreaming(
			prompt: Prompt,
			model: LLModel,
			tools: List<ToolDescriptor>
		): Flow<StreamFrame> = frames

		override suspend fun moderate(
			prompt: Prompt,
			model: LLModel
		): ModerationResult = throw UnsupportedOperationException("not used by these tests")

		override suspend fun models(): List<LLModel> = listOf(MODEL)

		override fun close() {
			closed = true
		}
	}

	private fun reply(vararg parts: MessagePart.ResponsePart): Message.Assistant =
		Message.Assistant(parts = parts.toList(), metaInfo = META, finishReason = "stop", id = "reply-1")

	private fun answerTo(reply: Message.Assistant): Message.Assistant =
		runBlocking { ToolCallTextRemovingPromptExecutor(ScriptedExecutor(reply)).execute(PROMPT, RESOLVED, emptyList()) }

	@Test
	fun `the text beside calls is removed, the thinking, the calls, their order and the metadata stay`() {
		val answer = answerTo(reply(MessagePart.Text("I correct it."), THINKING, FIRST, MessagePart.Text(" "), SECOND))

		assertThat(answer).isEqualTo(reply(THINKING, FIRST, SECOND))
	}

	@Test
	fun `a reply with text only, with calls only, or with thinking only is the same instance`() {
		listOf(
			reply(MessagePart.Text("Nothing to do.")),
			reply(THINKING, MessagePart.Text("Nothing to do.")),
			reply(THINKING, FIRST, SECOND),
			reply(THINKING)
		).forEach { assertThat(answerTo(it)).isSameInstanceAs(it) }
	}

	@Test
	fun `every overload that returns a whole reply removes the text`() {
		val executor = ToolCallTextRemovingPromptExecutor(ScriptedExecutor(reply(MessagePart.Text("Now."), FIRST)))
		val expected = reply(FIRST)

		runBlocking {
			assertThat(executor.execute(PROMPT, MODEL, emptyList())).isEqualTo(expected)
			assertThat(executor.execute(PROMPT, RESOLVED, emptyList())).isEqualTo(expected)
			assertThat(executor.executeMultipleChoices(PROMPT, MODEL, emptyList())).containsExactly(expected, expected)
			assertThat(executor.executeMultipleChoices(PROMPT, RESOLVED, emptyList())).containsExactly(expected, expected)
		}
	}

	@Test
	fun `streaming, the model list and close reach the delegate`() {
		val delegate = ScriptedExecutor(reply(FIRST))
		val executor = ToolCallTextRemovingPromptExecutor(delegate)

		assertThat(executor.executeStreaming(PROMPT, MODEL, emptyList())).isSameInstanceAs(delegate.frames)
		assertThat(runBlocking { executor.models() }).containsExactly(MODEL)
		executor.close()
		assertThat(delegate.closed).isTrue()
	}

	private companion object {
		val MODEL = LLModel(provider = LLMProvider.Ollama, id = "m", capabilities = emptyList(), contextLength = 1024)
		val RESOLVED = ResolvedModel(MODEL)
		val PROMPT = Prompt(messages = emptyList(), id = "text-beside-calls")
		val META = ResponseMetaInfo(Instant.DISTANT_PAST, inputTokensCount = 9, outputTokensCount = 3)
		val THINKING = MessagePart.Reasoning("S2 is free.")
		val FIRST = MessagePart.Tool.Call(id = "call-1", tool = "set_route", args = """{"train":"T1","target":"S2"}""")
		val SECOND = MessagePart.Tool.Call(id = "call-2", tool = "no_op", args = "{}")
	}
}
