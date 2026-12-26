/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import ai.koog.agents.core.agent.exception.AIAgentMaxNumberOfIterationsReachedException
import ai.koog.agents.core.agent.exception.AIAgentStuckInTheNodeException
import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.executor.clients.LLMClientException
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import kotlinx.serialization.SerializationException
import java.io.IOException

/**
 * Names the [SilentCycleCause] of a failed inference or a failed agent creation from its exception (Issue #1635,
 * decision 6 of the #1413 ruling). [SilentCycleCause.EXCEPTION] stays the catch-all; the rules, first match wins,
 * read the exception and its cause chain as Koog 1.5.0 reports them (pinned on the wire by
 * `SilentCycleCauseScriptedTest`):
 *
 * | Rule | Cause |
 * |---|---|
 * | `AIAgentMaxNumberOfIterationsReachedException` | [SilentCycleCause.ITERATIONS_EXHAUSTED] |
 * | an HTTP error whose body is Ollama's `error parsing tool call` | [SilentCycleCause.PARSE_ERROR] |
 * | a transport exception | [SilentCycleCause.TRANSPORT] |
 * | a `kotlinx.serialization` decoding failure in a malformed-reply cycle | [SilentCycleCause.TRANSPORT] |
 * | any other `kotlinx.serialization` decoding failure | [SilentCycleCause.PARSE_ERROR] |
 * | `AIAgentStuckInTheNodeException` | [SilentCycleCause.NO_TOOL_CALL] |
 * | anything else | [SilentCycleCause.EXCEPTION] |
 *
 * A transport exception is a `java.io.IOException` (refused, reset, timed-out connection), Koog's
 * `KoogHttpClientException` (an HTTP error status) or `LLMClientException` (a client failure such as a broken
 * stream). A malformed-reply cycle is one that saw a reply that was no JSON object
 * ([OllamaCycleReplies.malformedReply]); a decoding failure in any other cycle is tool-call arguments that are no
 * JSON object. `AIAgentStuckInTheNodeException` is a finished reply with neither text nor a tool call.
 *
 * Order edge: the Ollama tool-parse message rule is evaluated before the transport rules, so a chain carrying
 * both a tool-parse text and a transport exception classifies [SilentCycleCause.PARSE_ERROR]; inert on the
 * pinned wire shapes — re-check the order when adding a rule.
 *
 * The envelope rule exists because a cut or empty response body fails Koog's decoding exactly like a bad tool-call
 * argument does; only the observer, which parses the same body, can tell the broken stream apart.
 */
internal object InferenceFailureClassifier {
	/** Ollama's error text when it cannot parse the model's tool call (an HTTP 500 body). */
	const val OLLAMA_TOOL_PARSE_ERROR: String = "error parsing tool call"

	/** The cause of [failure]; [replies] is the cycle's reply sink, `null` when no inference ran. */
	fun classify(
		failure: Throwable,
		replies: OllamaCycleReplies?
	): SilentCycleCause {
		val chain = generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CHAIN).toList()
		return when {
			chain.any { it is AIAgentMaxNumberOfIterationsReachedException } -> {
				SilentCycleCause.ITERATIONS_EXHAUSTED
			}

			chain.any { it.message?.contains(OLLAMA_TOOL_PARSE_ERROR) == true } -> {
				SilentCycleCause.PARSE_ERROR
			}

			chain.any { it is IOException || it is KoogHttpClientException || it is LLMClientException } -> {
				SilentCycleCause.TRANSPORT
			}

			chain.any { isDecodingFailure(it) } -> {
				if (replies?.malformedReply == true) SilentCycleCause.TRANSPORT else SilentCycleCause.PARSE_ERROR
			}

			chain.any { it is AIAgentStuckInTheNodeException } -> {
				SilentCycleCause.NO_TOOL_CALL
			}

			else -> {
				SilentCycleCause.EXCEPTION
			}
		}
	}

	/**
	 * A failure to decode JSON: a [SerializationException], or the `IllegalArgumentException` kotlinx.serialization
	 * throws from a `JsonElement` cast (for example `jsonObject` on a string of tool-call arguments). The cast case
	 * is identified by the first stack frame's package (`kotlinx.serialization.`); correct for the pinned toolchain
	 * and pinned by test — a toolchain change that relocates the top frame would misroute a tool-call cast failure
	 * to [SilentCycleCause.EXCEPTION].
	 */
	private fun isDecodingFailure(failure: Throwable): Boolean =
		failure is SerializationException ||
			(
				failure is IllegalArgumentException &&
					failure.stackTrace
						.firstOrNull()
						?.className
						?.startsWith(KOTLINX_SERIALIZATION) == true
			)

	private const val KOTLINX_SERIALIZATION = "kotlinx.serialization."

	/** A guard against a cyclic cause chain. */
	private const val MAX_CHAIN = 16
}
