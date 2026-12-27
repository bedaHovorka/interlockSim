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

import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart

/**
 * [PromptExecutor] decorator that folds each [MessagePart.Tool.Result] into ordinary user text
 * naming the tool that produced it and whether it failed (Issue #847 round 3).
 *
 * ## Why
 *
 * Koog 1.5.0 *does* forward tool results to Ollama: `Prompt.toOllamaChatMessages` emits every
 * tool-result part as its own `OllamaChatMessageDTO(role = "tool", …)`, and
 * `KoogRealOllamaToolCallingTest.a rejected tool argument is corrected on a later call` proves
 * empirically that a real model reads such a result and corrects its next call from it. PR #891's
 * round-2 comment claimed the opposite — that `OllamaConverters.kt:115` drops them — but that line
 * is inside a helper assembling only the *text* half of a user turn, which skips tool parts by
 * design because the caller emits them separately. The `"Skipping unsupported message part"` WARN
 * it logs is noise, not data loss.
 *
 * What the Ollama transport genuinely cannot carry is everything *about* a result:
 *
 * 1. `OllamaChatMessageDTO` declares only `role`/`content`/`thinking`/`images`/`tool_calls` — no
 *    `tool_name`, no `is_error`. With four actuators on the surface, the model receives an
 *    anonymous payload and cannot tell which call it answers, nor that it was a rejection.
 * 2. A `Message.User` carrying only tool results still produces a `role="user"` message with empty
 *    content, so the wire sequence becomes `assistant(tool_calls) → user("") → tool(…)`.
 *
 * Plain text naming the tool and its outcome carries strictly more than the `role="tool"` message
 * can, and because `OllamaConverters`' `filterIsInstance<MessagePart.Tool.Result>()` then matches
 * nothing, the empty turn and the per-part WARN disappear with it.
 *
 * This is the transport of `ToolMode.INLINED_TOOL_CALLS`; `ToolMode.NATIVE_TOOL_RESULTS` sends the same text as a
 * `role="tool"` message instead ([NativeToolResultPromptExecutor], Issue #1638).
 *
 * ## Thinking and the chat template (Issue #1638, read from `/api/show`, no model run)
 *
 * The chat template of `thinkingcap-qwen-dispatcher:latest` (the same template as its parent
 * `hf.co/bottlecapai/ThinkingCap-Qwen3.8-27B-GGUF:Q4_K_M`, SHA-256 `c3cf9e34…7a81041`, read 2026-12-16) keeps an
 * assistant turn's reasoning when `preserve_thinking` is undefined or `true`; only with `preserve_thinking=false`
 * does it keep the reasoning just after the last user query, where a user turn counts as a query unless its whole
 * content is one `<tool_response>…</tool_response>`. The request never sets `preserve_thinking`, so under the
 * template's default the earlier reasoning of a cycle would stay in both tool modes. It does not reach the template:
 * Koog 1.5.0 (`toOllamaChatMessages`) replaces the text of every reasoning part by a line break, so `thinking` of an
 * earlier assistant message holds no text and the model never gets its earlier reasoning back, in either mode (known
 * limit, Goal 9C). With `preserve_thinking=false` both modes as built drop it: the inlined result is a user query
 * itself, and the native mode still sends Koog's empty user turn before its `role="tool"` message. The template reads
 * the reasoning from `reasoning_content`, while Koog sends it as `thinking`; whether Ollama maps one to the other is
 * not visible without a model run (the Order 10 grid, #1631, measures the behaviour).
 *
 * Applied to every provider rather than Ollama alone: the rewrite is a lossless upgrade for any
 * transport, and gating it on provider would make the prompt the model sees depend on which client
 * happened to be configured.
 *
 * @param delegate The real executor this one wraps; receives the rewritten prompt.
 *
 * @since Issue #847 (round 3)
 */
class ToolResultInliningPromptExecutor(
	delegate: PromptExecutor
) : ToolResultRewritingPromptExecutor(delegate) {
	override fun rewrite(userMessage: Message.User): Message.User {
		val results = userMessage.parts.filterIsInstance<MessagePart.Tool.Result>()
		val retained = userMessage.parts.filter { it !is MessagePart.Tool.Result }
		// Separated from any retained text so the two do not run together in the converter's
		// StringBuilder, which concatenates text parts with no delimiter of its own.
		val separator = if (retained.any { it is MessagePart.Text }) "\n" else ""
		val rendered = results.joinToString(separator = "\n", prefix = separator) { it.renderedToolResult() }
		return userMessage.copy(parts = retained + MessagePart.Text(rendered))
	}
}
