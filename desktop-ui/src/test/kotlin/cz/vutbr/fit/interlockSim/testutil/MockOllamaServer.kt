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
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * A mock Ollama for tests that must not reach a live one (Issue #1626): it answers `/api/show` with the configured
 * [capabilities] (or HTTP 404 when [pulled] is false), answers `/api/chat` with a finished text reply without a tool
 * call, and drops every connection while [dropping] is set (Ollama lost mid-run). The one dropping-mock helper of
 * `:desktop-ui` test sources; later leaves (#1621) reuse it.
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

	private val showCount = AtomicInteger()
	private val chatCount = AtomicInteger()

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

	private fun answer(request: RecordedRequest): MockResponse {
		when (request.path) {
			SHOW_PATH -> showCount.incrementAndGet()
			CHAT_PATH -> chatCount.incrementAndGet()
		}
		return when {
			dropping -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
			request.path == SHOW_PATH && !pulled -> json("""{"error":"model not found"}""").setResponseCode(NOT_FOUND)
			request.path == SHOW_PATH -> json(showBody())
			request.path == CHAT_PATH -> json(CHAT_REPLY)
			else -> json("{}")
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

	private companion object {
		const val SHOW_PATH = "/api/show"
		const val CHAT_PATH = "/api/chat"
		const val OK = 200
		const val NOT_FOUND = 404
		const val CHAT_REPLY =
			"""{"model":"test","message":{"role":"assistant","content":"Nothing to do."},"done":true,""" +
				""""done_reason":"stop","prompt_eval_count":900,"eval_count":5}"""
	}
}
