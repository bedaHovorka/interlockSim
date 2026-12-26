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
 * The transport of `ToolMode.NATIVE_TOOL_RESULTS` (Issue #1638, SP11.7): each [MessagePart.Tool.Result] stays a tool
 * result, so Koog 1.1.1 sends it as its own Ollama `role=tool` message, and its output is replaced by the text the
 * inlined transport writes ([renderedToolResult]: the tool's name, whether it failed, the output). The `role=tool`
 * message has no field for the name or the error flag, so nothing the inlined text carries is lost.
 *
 * What stays: Koog emits a `role=user` message for every `Message.User`, so a turn that carries only tool results
 * still sends an empty user message before its tool messages (`assistant(tool_calls) → user("") → tool(…)`). Only a
 * transport below Koog's converter could drop it; the Order 10 grid (#1631) measures this mode as it is.
 *
 * @param delegate The real executor this one wraps.
 */
class NativeToolResultPromptExecutor(
	delegate: PromptExecutor
) : ToolResultRewritingPromptExecutor(delegate) {
	override fun rewrite(userMessage: Message.User): Message.User =
		userMessage.copy(
			parts =
				userMessage.parts.map { part ->
					if (part is MessagePart.Tool.Result) part.named() else part
				}
		)
}

/** This result with its output replaced by [renderedToolResult]; its id, tool, error flag and cache control stay. */
private fun MessagePart.Tool.Result.named(): MessagePart.Tool.Result =
	MessagePart.Tool.Result(
		id = id,
		tool = tool,
		output = renderedToolResult(),
		isError = isError,
		cacheControl = cacheControl
	)
