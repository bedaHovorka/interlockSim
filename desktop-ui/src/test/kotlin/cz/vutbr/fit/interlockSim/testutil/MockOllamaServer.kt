/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * A mock Ollama for tests that must not reach a live one (Issue #1626): it answers `/api/show` with the configured
 * [capabilities] (or HTTP 404 when [pulled] is false), answers `/api/chat` with a finished text reply without a tool
 * call, and drops every connection while [dropping] is set (Ollama lost mid-run). The one dropping-mock helper of
 * `:desktop-ui` test sources; later leaves (#1621) reuse it.
 *
 * Issue #1621 (the SP10 CI gate) adds a lost model keyed on the `/api/chat` requests alone: [chatReply] scripts the
 * reply to each answered chat request from its body, and from the [dropChatFrom]-th chat request on the server reads
 * each chat request and then drops the connection. Every chat request body is kept in [chatBodies], and
 * [onChatRequest] sees each one (index and body) before it is answered or dropped. `/api/show` keeps answering.
 */
class MockOllamaServer : AutoCloseable {
	/** The capabilities `/api/show` reports; the default is a tool-capable thinking model. */
	@Volatile
	var capabilities: List<String> = listOf("completion", "tools", "thinking")

	/** `false` answers `/api/show` with HTTP 404: the model is not pulled. */
	@Volatile
	var pulled: Boolean = true

	/** While `true`, every connection is dropped at its start. */
	@Volatile
	var dropping: Boolean = false

	/**
	 * The 1-based index of the first `/api/chat` request that is dropped after it is read; every later chat request
	 * is dropped too. `null` (the default) drops none. Only `/api/chat` requests count, never `/api/show`.
	 */
	@Volatile
	var dropChatFrom: Int? = null

	/** The body of the reply to an answered `/api/chat` request, from that request's body. */
	@Volatile
	var chatReply: (requestBody: String) -> String = { CHAT_REPLY }

	/** Called with the 1-based index and the body of each `/api/chat` request, before it is answered or dropped. */
	@Volatile
	var onChatRequest: (index: Int, requestBody: String) -> Unit = { _, _ -> }

	private val showCount = AtomicInteger()
	private val chatCount = AtomicInteger()
	private val bodies = CopyOnWriteArrayList<String>()

	private val server =
		MockWebServer().apply {
			dispatcher =
				object : MockDispatcher() {
					override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
				}
			start()
		}

	/** The base URL, as `OLLAMA_BASE_URL` would name it (no trailing slash). */
	val baseUrl: String
		get() = server.url("/").toString().trimEnd('/')

	/** How many `/api/show` requests reached the server (dropped ones included). */
	val showRequests: Int
		get() = showCount.get()

	/** How many `/api/chat` requests reached the server (dropped ones included). */
	val chatRequests: Int
		get() = chatCount.get()

	/** The bodies of the `/api/chat` requests in arrival order, dropped ones included. */
	val chatBodies: List<String>
		get() = bodies.toList()

	private fun answer(request: RecordedRequest): MockResponse {
		var chatIndex = 0
		var chatBody = ""
		when (request.path) {
			SHOW_PATH -> {
				showCount.incrementAndGet()
			}

			CHAT_PATH -> {
				chatBody = request.body.readUtf8()
				bodies += chatBody
				chatIndex = chatCount.incrementAndGet()
				onChatRequest(chatIndex, chatBody)
			}
		}
		val dropFrom = dropChatFrom
		return when {
			dropping -> {
				MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
			}

			request.path == CHAT_PATH && dropFrom != null && chatIndex >= dropFrom -> {
				MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
			}

			request.path == SHOW_PATH && !pulled -> {
				json("""{"error":"model not found"}""").setResponseCode(NOT_FOUND)
			}

			request.path == SHOW_PATH -> {
				json(showBody())
			}

			request.path == CHAT_PATH -> {
				json(chatReply(chatBody))
			}

			else -> {
				json("{}")
			}
		}
	}

	private fun showBody(): String =
		"""{"modelfile":"FROM test\n","parameters":"","capabilities":[""" +
			capabilities.joinToString(",") { "\"$it\"" } + "]}"

	private fun json(body: String): MockResponse =
		MockResponse().setResponseCode(OK).setHeader("Content-Type", "application/json").setBody(body)

	override fun close() {
		server.shutdown()
	}

	companion object {
		private const val SHOW_PATH = "/api/show"
		private const val CHAT_PATH = "/api/chat"
		private const val OK = 200
		private const val NOT_FOUND = 404

		/** The default `/api/chat` reply: a finished text answer without a tool call. */
		const val CHAT_REPLY =
			"""{"model":"test","message":{"role":"assistant","content":"Nothing to do."},"done":true,""" +
				""""done_reason":"stop","prompt_eval_count":900,"eval_count":5}"""
	}
}
