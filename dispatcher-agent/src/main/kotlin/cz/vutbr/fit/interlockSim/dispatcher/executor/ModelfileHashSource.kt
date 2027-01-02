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

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.time.Duration

/**
 * Reads the model profile of an LLM run at run start (Issue #1342): which Modelfile the Ollama tag
 * resolves to, and its `num_predict` cap. An interface so the run wiring can be tested without a
 * live Ollama; [OllamaModelfileHashSource] is the production source.
 */
fun interface ModelfileHashSource {
	/**
	 * Returns the profile of [tag]. Never throws: a failed read returns the tag with both figures
	 * `null` (not measured).
	 */
	fun fetch(tag: String): ModelProfileRecord

	/**
	 * The profile of [tag] together with what the read learned about the model's availability (Issue #1626), from
	 * the same one read. Never throws. The default wraps [fetch] and measures no availability
	 * ([ModelAvailability.NotMeasured]); [OllamaModelfileHashSource] reads both from its one `/api/show` reply.
	 */
	fun show(tag: String): ModelShowReply = ModelShowReply(fetch(tag), ModelAvailability.NotMeasured)
}

/**
 * [ModelfileHashSource] over Ollama's `POST /api/show {"model": <tag>}`, called once at run start
 * before the first cycle (Issue #1342).
 *
 * The hash is the SHA-256 of the stable form of the returned `modelfile` string
 * ([OllamaModelfileHashSource.stableModelfileText], Issue #1835) as UTF-8 bytes, in lowercase hex;
 * `num_predict` is parsed from the returned `parameters` text (one `name value` pair per line).
 * The call runs on its own short-lived Ktor CIO client, bounded by [timeout] and closed after use —
 * it is not a Koog `OllamaClient`, so the dispatcher's client funnel (`cancellableOllamaClient`)
 * does not apply. Any failure (unreachable, error status, unparseable reply, timeout) records `null`
 * for both figures and logs one warning.
 *
 * @param endpoint The Ollama base URL, without a trailing slash (`OllamaExecutorConfig.ollamaEndpoint`).
 * @param timeout Upper bound of the whole call, connect included.
 */
class OllamaModelfileHashSource(
	private val endpoint: String,
	private val timeout: Duration = DEFAULT_TIMEOUT
) : ModelfileHashSource {
	companion object {
		private val logger = KotlinLogging.logger {}

		/** Default bound of the `/api/show` call; it only reads metadata, so a few seconds suffice. */
		val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(5)

		/** The Ollama endpoint that returns a tag's Modelfile and parameters. */
		const val SHOW_PATH: String = "/api/show"

		private val NUM_PREDICT_LINE = Regex("""^\s*num_predict\s+(-?\d+)\s*$""", RegexOption.MULTILINE)
		private val json = Json { ignoreUnknownKeys = true }

		private const val HTTP_NOT_FOUND = 404

		/**
		 * Whether [failure] of the `/api/show` read means that a bound expired (Issue #1995): of the whole call, the
		 * request, the connect or the socket. A [CancellationException] here is `withTimeout`'s own: `runBlocking`
		 * is the outermost coroutine, so no parent cancellation can arrive through it. [ConnectTimeoutException] is a
		 * subclass of `java.net.ConnectException`, which a refused connection throws, so only the subclass counts.
		 */
		internal fun isExpiredBound(failure: Throwable): Boolean =
			failure is CancellationException ||
				failure is HttpRequestTimeoutException ||
				failure is ConnectTimeoutException ||
				failure is SocketTimeoutException

		/**
		 * The capability names of an `/api/show` reply (Issue #1626): the strings of its `capabilities` array; empty
		 * when the reply has none (an Ollama too old to report them), so such a model does not pass as tool-capable.
		 */
		internal fun capabilitiesOf(reply: JsonObject): Set<String> =
			(reply["capabilities"] as? JsonArray)
				?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
				?.toSet()
				?: emptySet()

		/**
		 * The form of [modelfile] that is hashed (Issue #1835): `/api/show` lists the `PARAMETER` statements in no
		 * fixed order, so they are sorted by their key into the places the `PARAMETER` statements take. The order
		 * within one key (several `stop` lines) is kept, and every other byte stays. A statement with a quoted value
		 * (`"…"` or `"""…"""`) runs to the first line that ends with its closing quote, as Ollama's parser reads it
		 * (a quote inside a line closes nothing), so a line inside `TEMPLATE`, `SYSTEM` or `LICENSE` is never moved.
		 * A text with an unclosed quote is returned as it is.
		 */
		internal fun stableModelfileText(modelfile: String): String {
			val lines = modelfile.split('\n')
			val statements = mutableListOf<String>()
			var index = 0
			while (index < lines.size) {
				val end = statementEnd(lines, index) ?: return modelfile
				statements += lines.subList(index, end + 1).joinToString("\n")
				index = end + 1
			}
			val places = statements.indices.filter { PARAMETER_KEY.containsMatchIn(statements[it]) }
			val sorted = places.map { statements[it] }.sortedBy { PARAMETER_KEY.find(it)!!.groupValues[1] }
			places.zip(sorted).forEach { (place, statement) -> statements[place] = statement }
			return statements.joinToString("\n")
		}

		/** The last line of the statement that starts at [start], or `null` when its quoted value never closes. */
		private fun statementEnd(
			lines: List<String>,
			start: Int
		): Int? {
			val opening = QUOTE_OPENING.find(lines[start]) ?: return start
			val quote = opening.groupValues[1]
			var line = start
			var from = opening.range.last + 1
			while (line < lines.size) {
				if (lines[line].substring(from).trimEnd().endsWith(quote)) return line
				line++
				from = 0
			}
			return null
		}

		/** A `PARAMETER` statement; group 1 is its key. */
		private val PARAMETER_KEY = Regex("""^\s*PARAMETER\s+(\S+)""", RegexOption.IGNORE_CASE)

		/**
		 * The opening quote of a statement's value: after the command word, and after the key of `PARAMETER` or the
		 * role of `MESSAGE`. A comment line opens none.
		 */
		private val QUOTE_OPENING =
			Regex("""^\s*(?:(?:PARAMETER|MESSAGE)\s+\S+|[a-z]+)\s+(\"\"\"|\")""", RegexOption.IGNORE_CASE)

		/** SHA-256 of [text] as UTF-8 bytes, in lowercase hex. */
		internal fun sha256Hex(text: String): String =
			MessageDigest
				.getInstance("SHA-256")
				.digest(text.toByteArray(Charsets.UTF_8))
				.joinToString("") { "%02x".format(it) }

		/**
		 * The `num_predict` value of an `/api/show` `parameters` text, or `null` when it sets none or
		 * sets a non-positive one: Ollama reads `num_predict -1` (its own "no cap" sentinel) and `0`
		 * the same way, while the record's KDoc defines `numPredict == null` as "no cap is
		 * configured", so a non-positive figure in the run JSON would read as a cap that is not there.
		 */
		internal fun numPredictOf(parameters: String?): Int? =
			parameters
				?.let {
					NUM_PREDICT_LINE
						.find(it)
						?.groupValues
						?.get(1)
						?.toIntOrNull()
				}?.takeIf { it > 0 }
	}

	override fun fetch(tag: String): ModelProfileRecord = show(tag).profile

	/**
	 * The one `/api/show` read of [tag] (Issue #1626): the profile and the model's availability. A bound that
	 * expired, of the whole call, the request, the connect or the socket, is [ModelAvailability.TimedOut] (Issue
	 * #1995); any other missing HTTP reply (a refused connection, an unknown host) is
	 * [ModelAvailability.Unreachable]; HTTP 404 is [ModelAvailability.NotPulled]; another error status or an
	 * unreadable reply is [ModelAvailability.Failed].
	 */
	override fun show(tag: String): ModelShowReply =
		try {
			runBlocking { withTimeout(timeout.toMillis()) { request(tag) } }
		} catch (e: Exception) {
			if (isExpiredBound(e)) {
				timedOut(tag, e)
			} else {
				val reason = e.message ?: e.javaClass.simpleName
				ModelShowReply(unmeasured(tag, reason, e), ModelAvailability.Unreachable(reason))
			}
		}

	private fun timedOut(
		tag: String,
		cause: Exception
	): ModelShowReply {
		val reason = "the call did not finish within ${timeout.toMillis()} ms"
		return ModelShowReply(unmeasured(tag, reason, cause), ModelAvailability.TimedOut(reason))
	}

	private suspend fun request(tag: String): ModelShowReply {
		val client =
			HttpClient(CIO) {
				install(HttpTimeout) {
					requestTimeoutMillis = timeout.toMillis()
					connectTimeoutMillis = timeout.toMillis()
				}
			}
		return client.use {
			val response =
				it.post("$endpoint$SHOW_PATH") {
					contentType(ContentType.Application.Json)
					setBody(buildJsonObject { put("model", tag) }.toString())
				}
			val body = response.bodyAsText()
			if (!response.status.isSuccess()) {
				val reason = "Ollama answered HTTP ${response.status.value}"
				val availability =
					if (response.status.value == HTTP_NOT_FOUND) {
						ModelAvailability.NotPulled
					} else {
						ModelAvailability.Failed(reason)
					}
				return ModelShowReply(unmeasured(tag, reason, null), availability)
			}
			val reply =
				runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
					?: return failed(tag, "the reply is not a JSON object")
			// `as? JsonPrimitive`, never `jsonPrimitive`: a field of the wrong shape must not throw
			// out of the read, which would trade the clean English reason below for a raw
			// IllegalArgumentException in the warning — the same deliberate read
			// OllamaReplyObserver.observe makes on the /api/chat side.
			val modelfile =
				(reply["modelfile"] as? JsonPrimitive)?.contentOrNull
					?: return failed(tag, "the reply has no modelfile")
			ModelShowReply(
				ModelProfileRecord(
					tag = tag,
					modelfileSha256 = sha256Hex(stableModelfileText(modelfile)),
					numPredict = numPredictOf((reply["parameters"] as? JsonPrimitive)?.contentOrNull)
				),
				ModelAvailability.Shown(capabilitiesOf(reply))
			)
		}
	}

	private fun failed(
		tag: String,
		reason: String
	): ModelShowReply = ModelShowReply(unmeasured(tag, reason, null), ModelAvailability.Failed(reason))

	private fun unmeasured(
		tag: String,
		reason: String,
		cause: Throwable?
	): ModelProfileRecord {
		logger.warn {
			"OllamaModelfileHashSource: could not read the Modelfile hash of '$tag' from $endpoint$SHOW_PATH " +
				"($reason); the profile is recorded as not measured" +
				(cause?.let { " [${it.javaClass.simpleName}]" } ?: "")
		}
		return ModelProfileRecord(tag = tag, modelfileSha256 = null, numPredict = null)
	}
}
