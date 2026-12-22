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

import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptCapture
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private val logger = KotlinLogging.logger {}

/**
 * What one Ollama `/api/chat` reply said about its own size and end (Issue #1635): `eval_count`, the character
 * lengths of the `thinking` and `content` fields as Ollama returns them, and `done_reason`. Ollama reports one
 * `eval_count` for thinking and content together; no token split is derived by estimate.
 *
 * @property evalCount The reply's `eval_count`, `null` when it carried none.
 * @property thinkingChars The length of `message.thinking`, `0` when absent.
 * @property contentChars The length of `message.content`, `0` when absent.
 * @property doneReason The reply's `done_reason`, `null` when absent.
 * @property promptEvalCount The reply's `prompt_eval_count` (Issue #1637): the prompt tokens Ollama reports for the
 *   call, read from Ollama's own reply, never through a proxy; `null` when the reply carried none.
 */
data class OllamaReplyFacts(
	val evalCount: Int?,
	val thinkingChars: Int,
	val contentChars: Int,
	val doneReason: String?,
	val promptEvalCount: Int? = null
)

/**
 * What the `/api/chat` replies of ONE dispatcher cycle said about how their generation ended
 * (Issue #1342).
 *
 * Koog 1.1.1 drops Ollama's `done_reason`: its `OllamaChatResponseDTO` decodes only `model`,
 * `message`, `done`, `prompt_eval_count` and `eval_count`, and `OllamaClient.parseResponse` leaves
 * `Message.Assistant.finishReason` null. A generation cut by the model profile's `num_predict`
 * (`done_reason == "length"`) therefore looks to Koog like an ordinary, possibly empty answer.
 * [OllamaReplyObserver] reads the reply on the module's own Ktor base client and records it here.
 *
 * A coroutine-context element: `KoogAgentPlanAdapter` installs a fresh instance around each
 * cycle's inference (`withContext(replies)`), Koog's agent and client run inside that context, and
 * the plugin hook finds it with `currentCoroutineContext()`. A request made outside a cycle (the
 * connectivity check, a test) finds none and records nothing.
 *
 * Rule: a cycle is [generationCut] when ANY of its replies was cut — a cycle can make several
 * `/api/chat` calls (a tool call, then the final reply).
 *
 * Second flag for the actuator gate (the emission fix of the 2026-11-27 round): [lastReplyCut]
 * says whether the reply just observed — the one whose payload Koog's tool loop is executing —
 * was cut, and is re-set on every [record]. A complete reply of the same cycle keeps acting: only
 * the cut reply's payload is sealed (see `agents.tools.ToolArgs.cutReplyToolRefusal`).
 */
class OllamaCycleReplies : AbstractCoroutineContextElement(Key) {
	/** The context key of [OllamaCycleReplies]. */
	companion object Key : CoroutineContext.Key<OllamaCycleReplies>

	private val cut = AtomicBoolean(false)
	private val replies = AtomicInteger(0)
	private val evalCount = AtomicReference<Int?>(null)
	private val lastReplyCutFlag = AtomicBoolean(false)
	private val facts = ConcurrentLinkedQueue<OllamaReplyFacts>()
	private val malformed = AtomicBoolean(false)

	/** Every observed and parsed reply of the cycle, in arrival order (Issue #1635). */
	val replyFacts: List<OllamaReplyFacts>
		get() = facts.toList()

	/**
	 * `true` when the latest `/api/chat` reply of the cycle could not be parsed as a JSON object (Issue #1635): the
	 * response envelope itself was broken (an empty or cut body), which no model output can cause, so a decoding
	 * failure after it is a transport failure, not a parse error of the model's answer. A parsed reply clears it:
	 * the one retry of a cycle reuses this sink, and its bad tool-call arguments stay a parse error.
	 */
	val malformedReply: Boolean
		get() = malformed.get()

	/** `true` when at least one `/api/chat` reply of the cycle ended with `done_reason == "length"`. */
	val generationCut: Boolean
		get() = cut.get()

	/** How many `/api/chat` replies of the cycle were observed and parsed. */
	val replyCount: Int
		get() = replies.get()

	/** `eval_count` of the last observed reply, or `null` when none was observed or it had none. */
	val lastEvalCount: Int?
		get() = evalCount.get()

	/**
	 * `true` when the reply just observed was cut. Koog's tool loop executes a reply's tool calls
	 * after that reply's response has run through the hook, so at tool-execution time this is the
	 * cut state of the reply whose payload is on stage.
	 */
	val lastReplyCut: Boolean
		get() = lastReplyCutFlag.get()

	internal fun record(
		doneReason: String?,
		evalCount: Int?,
		thinkingChars: Int = 0,
		contentChars: Int = 0,
		promptEvalCount: Int? = null
	) {
		replies.incrementAndGet()
		malformed.set(false)
		facts.add(OllamaReplyFacts(evalCount, thinkingChars, contentChars, doneReason, promptEvalCount))
		this.evalCount.set(evalCount)
		// Re-set per reply, not cleared only on a cut: a complete reply after an earlier cut must
		// not be sealed by the actuator gate.
		lastReplyCutFlag.set(doneReason == OllamaReplyObserver.DONE_REASON_LENGTH)
		if (doneReason == OllamaReplyObserver.DONE_REASON_LENGTH) {
			cut.set(true)
		}
	}

	/** Records a `/api/chat` reply that could not be parsed (Issue #1635). */
	internal fun recordMalformed() {
		malformed.set(true)
	}
}

/**
 * The Ktor client plugin that reads `done_reason`, `eval_count`, `prompt_eval_count` (Issue #1637) and the lengths
 * of `message.thinking` and `message.content` (Issue #1635) from every Ollama `/api/chat` reply and records them on
 * the calling cycle's [OllamaCycleReplies] (Issue #1342, option A of the agent-architect ruling).
 *
 * Installed on the base client of [cancellableOllamaHttpClientFactory], so every Koog
 * `OllamaClient` of the module carries it: `KtorKoogHttpClient.Factory` derives its served client
 * with `baseClient.config(...)`, which copies installed plugins. Ktor 3 saves a non-streaming
 * response body, so reading it here leaves it intact for Koog's own `bodyAsText()` (pinned by
 * `OllamaReplyObserverProbeTest`).
 *
 * Only `/api/chat` is observed. The model prewarmer's `/api/generate` request (`num_predict=1`,
 * always cut) goes over the JDK client and never reaches this plugin; the path filter would ignore
 * it anyway. An unparseable reply logs one warning and marks only [OllamaCycleReplies.malformedReply];
 * a field of the wrong JSON shape reads as absent. The hook never fails the request it observes.
 */
object OllamaReplyObserver {
	/** The Ollama path whose replies are observed. */
	const val CHAT_PATH: String = "/api/chat"

	/** Ollama's `done_reason` for a generation stopped by `num_predict`. */
	const val DONE_REASON_LENGTH: String = "length"

	private val json = Json { ignoreUnknownKeys = true }

	/** The plugin instance; install with [installOllamaReplyObserver]. */
	val plugin: ClientPlugin<Unit> =
		createClientPlugin("OllamaReplyObserver") {
			onResponse { response ->
				if (!response.call.request.url.encodedPath
						.endsWith(CHAT_PATH)
				) {
					return@onResponse
				}
				val context = currentCoroutineContext()
				val replies = context[OllamaCycleReplies]
				val capture = context[PromptCapture.CycleCapture]
				if (replies == null && capture == null) return@onResponse
				val body = response.bodyAsText()
				val envelope = envelopeOf(body)
				if (replies != null) observe(envelope, replies)
				// Issue #1727: the diagnostic capture keeps the model's own reply (content, thinking, tool calls),
				// off the envelope this hook parsed once for both consumers.
				if (capture != null) capture.recordParsedReply(envelope?.get("message"), body)
			}
		}

	/** Parses one `/api/chat` reply body and records it on [replies]; exposed for unit tests. */
	internal fun observe(
		body: String,
		replies: OllamaCycleReplies
	) = observe(envelopeOf(body), replies)

	/** One reply body parsed as its JSON object, `null` when it is not one. */
	private fun envelopeOf(body: String): JsonObject? =
		try {
			json.parseToJsonElement(body) as? JsonObject
		} catch (e: SerializationException) {
			null
		}

	/** Records one already-parsed reply envelope on [replies]; `null` is the unparseable body's mark. */
	internal fun observe(
		reply: JsonObject?,
		replies: OllamaCycleReplies
	) {
		if (reply == null) {
			logger.warn { "OllamaReplyObserver: could not parse an Ollama /api/chat reply; the cycle is not marked" }
			replies.recordMalformed()
			return
		}
		val message = reply["message"] as? JsonObject
		// `as? JsonPrimitive`, never `jsonPrimitive`: an object or array here must not throw out of
		// the plugin hook, which would fail the dispatcher's request instead of marking nothing.
		replies.record(
			doneReason = (reply["done_reason"] as? JsonPrimitive)?.contentOrNull,
			evalCount = (reply["eval_count"] as? JsonPrimitive)?.intOrNull,
			thinkingChars = (message?.get("thinking") as? JsonPrimitive)?.contentOrNull?.length ?: 0,
			contentChars = (message?.get("content") as? JsonPrimitive)?.contentOrNull?.length ?: 0,
			promptEvalCount = (reply["prompt_eval_count"] as? JsonPrimitive)?.intOrNull
		)
	}
}

/** Installs [OllamaReplyObserver] on this client configuration. */
fun HttpClientConfig<*>.installOllamaReplyObserver() {
	install(OllamaReplyObserver.plugin)
}
