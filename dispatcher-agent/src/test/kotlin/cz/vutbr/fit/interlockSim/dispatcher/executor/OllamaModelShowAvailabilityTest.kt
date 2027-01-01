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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.dispatcher.SHOW_READ_GUARD
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.CancellationException

/** What the one `/api/show` read learns about the model's availability (Issue #1626). No live Ollama is called. */
@DisplayName("OllamaModelfileHashSource.show: availability (Issue #1626)")
class OllamaModelShowAvailabilityTest {
	private lateinit var server: MockWebServer

	@BeforeEach
	fun setUp() {
		server = MockWebServer().also { it.start() }
	}

	@AfterEach
	fun tearDown() {
		server.shutdown()
	}

	private fun source() = OllamaModelfileHashSource(server.url("/").toString().trimEnd('/'), SHOW_READ_GUARD)

	private fun json(
		code: Int,
		body: String
	) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

	@Test
	fun `a reply with capabilities is shown with them and keeps the profile`() {
		server.enqueue(json(200, """{"modelfile":"FROM x\n","parameters":"","capabilities":["completion","tools"]}"""))

		val reply = source().show(TAG)

		assertThat(reply.availability).isEqualTo(ModelAvailability.Shown(setOf("completion", "tools")))
		assertThat(reply.profile.modelfileSha256).isNotNull()
		assertThat(server.requestCount).isEqualTo(1)
	}

	@Test
	fun `a reply without capabilities reports none`() {
		server.enqueue(json(200, """{"modelfile":"FROM x\n","parameters":""}"""))

		assertThat(source().show(TAG).availability).isEqualTo(ModelAvailability.Shown(emptySet()))
	}

	@Test
	fun `HTTP 404 means the model is not pulled`() {
		server.enqueue(json(404, """{"error":"model 'x' not found"}"""))

		assertThat(source().show(TAG).availability).isEqualTo(ModelAvailability.NotPulled)
	}

	@Test
	fun `another error status is a failed reply`() {
		server.enqueue(json(500, """{"error":"boom"}"""))

		assertThat(source().show(TAG).availability).isInstanceOf(ModelAvailability.Failed::class)
	}

	@Test
	fun `a closed port is unreachable`() {
		// The long bound: a loaded machine must not turn a refused connect into TimedOut.
		val closed = OllamaModelfileHashSource("http://127.0.0.1:9", SHOW_READ_GUARD)

		assertThat(closed.show(TAG).availability).isInstanceOf(ModelAvailability.Unreachable::class)
	}

	@Test
	fun `a server that does not answer within the bound has timed out`() {
		server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
		val bound = Duration.ofMillis(BOUND_MILLIS)
		val silent = OllamaModelfileHashSource(server.url("/").toString().trimEnd('/'), bound)

		assertThat(silent.show(TAG).availability)
			.isEqualTo(ModelAvailability.TimedOut("the call did not finish within $BOUND_MILLIS ms"))
	}

	@Test
	fun `only an expired bound counts as timed out`() {
		val expired =
			listOf(
				CancellationException("whole call"),
				HttpRequestTimeoutException("http://ollama", BOUND_MILLIS),
				ConnectTimeoutException("connect"),
				SocketTimeoutException("socket")
			)
		val notExpired = listOf(ConnectException("refused"), UnresolvedAddressException())

		assertThat(expired.map(OllamaModelfileHashSource::isExpiredBound)).isEqualTo(List(expired.size) { true })
		assertThat(notExpired.map(OllamaModelfileHashSource::isExpiredBound)).isEqualTo(List(notExpired.size) { false })
	}

	@Test
	fun `fetch is the profile of the same one read`() {
		server.enqueue(json(200, """{"modelfile":"FROM x\n","parameters":"num_predict 64","capabilities":["tools"]}"""))

		assertThat(source().fetch(TAG).numPredict).isEqualTo(64)
		assertThat(server.requestCount).isEqualTo(1)
	}

	private companion object {
		const val TAG = "qwen2.5:7b-capped"
		const val BOUND_MILLIS = 300L
	}
}
