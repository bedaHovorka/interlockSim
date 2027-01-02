/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelAvailability
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelShowReply
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelfileHashSource
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The LLM run preflight's verdicts and its one read (Issue #1626). No live Ollama is called. */
@DisplayName("LlmRunPreflight (Issue #1626)")
class LlmRunPreflightTest {
	private fun reply(availability: ModelAvailability) =
		ModelShowReply(ModelProfileRecord(TAG, modelfileSha256 = null, numPredict = null), availability)

	private fun messageOf(verdict: PreflightVerdict?): String = (verdict as PreflightVerdict.Failed).message

	@Test
	fun `a pulled model that reports tools passes`() {
		assertThat(LlmRunPreflight.evaluate(reply(ModelAvailability.Shown(setOf("completion", "tools"))), null, ENDPOINT))
			.isEqualTo(PreflightVerdict.Passed)
	}

	@Test
	fun `a model without tools fails with a message that names the model and the next step`() {
		val message =
			messageOf(LlmRunPreflight.evaluate(reply(ModelAvailability.Shown(setOf("completion"))), null, ENDPOINT))

		assertThat(message).contains("'$TAG'")
		assertThat(message).contains("'tools'")
		assertThat(message).contains("ollama pull")
	}

	@Test
	fun `a model that is not pulled fails with its pull command`() {
		assertThat(messageOf(LlmRunPreflight.evaluate(reply(ModelAvailability.NotPulled), null, ENDPOINT)))
			.contains("ollama pull $TAG")
	}

	@Test
	fun `Ollama down at start fails with a message that names OLLAMA_BASE_URL and the next step`() {
		val message =
			messageOf(LlmRunPreflight.evaluate(reply(ModelAvailability.Unreachable("Connection refused")), null, ENDPOINT))

		assertThat(message).contains(ENDPOINT)
		assertThat(message).contains("OLLAMA_BASE_URL")
		assertThat(message).contains("Start Ollama or set OLLAMA_BASE_URL")
		assertThat(message).contains("not reachable")
	}

	@Test
	fun `an answer with an error does not tell the user to start Ollama`() {
		val message =
			messageOf(LlmRunPreflight.evaluate(reply(ModelAvailability.Failed(REASON)), null, ENDPOINT))

		assertThat(message).contains("$ENDPOINT (OLLAMA_BASE_URL)")
		assertThat(message).contains(REASON)
		assertThat(message).contains("Check this error and that OLLAMA_BASE_URL names an Ollama")
		assertThat(message).doesNotContain("Start Ollama")
	}

	@Test
	fun `a read that ran out of time does not say that Ollama is down`() {
		val message =
			messageOf(LlmRunPreflight.evaluate(reply(ModelAvailability.TimedOut(REASON)), null, ENDPOINT))

		assertTimedOutMessage(message, ENDPOINT)
		assertThat(message).contains(REASON)
	}

	@Test
	fun `a silent server past the source bound is reported as not answering in time`() {
		assertSilentServerTimesOut(sourceBound = Duration.ofMillis(BOUND_MILLIS), holderBound = SHOW_READ_GUARD)
	}

	@Test
	fun `a silent server past the holder bound is reported as not answering in time`() {
		assertSilentServerTimesOut(sourceBound = SHOW_READ_GUARD, holderBound = Duration.ofMillis(BOUND_MILLIS))
	}

	private fun assertSilentServerTimesOut(
		sourceBound: Duration,
		holderBound: Duration
	) {
		MockWebServer().use { server ->
			server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
			val endpoint = server.url("/").toString().trimEnd('/')
			val source = OllamaModelfileHashSource(endpoint, sourceBound)
			val holder = ModelProfileHolder(holderBound).also { it.start(TAG, source) }

			assertTimedOutMessage(messageOf(LlmRunPreflight.check(holder, null, endpoint)), endpoint)
		}
	}

	private fun assertTimedOutMessage(
		message: String,
		endpoint: String
	) {
		assertThat(message).contains("did not answer in time")
		assertThat(message).contains("$endpoint (OLLAMA_BASE_URL)")
		assertThat(message).doesNotContain("not reachable")
		assertThat(message).doesNotContain("Start Ollama")
	}

	@Test
	fun `a profile that sets think needs the thinking capability`() {
		val toolsOnly = reply(ModelAvailability.Shown(setOf("tools")))

		assertThat(messageOf(LlmRunPreflight.evaluate(toolsOnly, true, ENDPOINT))).contains("'thinking'")
		assertThat(LlmRunPreflight.evaluate(toolsOnly, false, ENDPOINT)).isEqualTo(PreflightVerdict.Passed)
		assertThat(LlmRunPreflight.evaluate(reply(ModelAvailability.Shown(setOf("tools", "thinking"))), true, ENDPOINT))
			.isEqualTo(PreflightVerdict.Passed)
	}

	@Test
	fun `a source that measures no availability does not pass`() {
		val verdict = LlmRunPreflight.evaluate(reply(ModelAvailability.NotMeasured), null, ENDPOINT)

		assertThat(verdict).isInstanceOf(PreflightVerdict.Failed::class)
		assertThat(messageOf(verdict), name = "the next step").contains("ollama show $TAG")
	}

	@Test
	fun `a run with no started read is no LLM run and is not checked`() {
		assertThat(LlmRunPreflight.check(ModelProfileHolder(), null, ENDPOINT)).isNull()
		assertThat(LlmRunPreflight.check(null, null, ENDPOINT)).isNull()
	}

	@Test
	fun `the preflight reads the run's one read and makes no second show call`() {
		MockWebServer().use { server ->
			server.enqueue(showReply("""["completion","tools"]"""))
			val endpoint = server.url("/").toString().trimEnd('/')
			val source = OllamaModelfileHashSource(endpoint, SHOW_READ_GUARD)
			val holder = ModelProfileHolder(SHOW_READ_GUARD).also { it.start(TAG, source) }

			val verdict = LlmRunPreflight.check(holder, null, endpoint)
			// The recorder's read of the same run comes later and must not ask again.
			holder.awaitBlocking()

			assertThat(verdict).isEqualTo(PreflightVerdict.Passed)
			assertThat(server.requestCount, name = "/api/show requests").isEqualTo(1)
		}
	}

	@Test
	fun `the preflight waits for the read with the holder's bound`() {
		// The source hangs until the test releases it, so no reader thread outlives the test.
		val release = CountDownLatch(1)
		val sourceReturned = AtomicBoolean(false)
		val hanging =
			ModelfileHashSource {
				release.await(HANG_MILLIS, TimeUnit.MILLISECONDS)
				sourceReturned.set(true)
				error("unreachable")
			}
		val holder = ModelProfileHolder(Duration.ofMillis(BOUND_MILLIS)).also { it.start(TAG, hanging) }

		try {
			val verdict = LlmRunPreflight.check(holder, null, ENDPOINT)

			assertTimedOutMessage(messageOf(verdict), ENDPOINT)
			assertThat(sourceReturned.get(), name = "returned while the source still hangs").isEqualTo(false)
		} finally {
			release.countDown()
		}
	}

	private companion object {
		const val TAG = "qwen2.5:7b-capped"
		const val ENDPOINT = "http://127.0.0.1:9"
		const val BOUND_MILLIS = 300L
		const val HANG_MILLIS = 5_000L
		const val REASON = "the call did not finish within 300 ms"

		fun showReply(capabilities: String): MockResponse =
			MockResponse()
				.setResponseCode(200)
				.setHeader("Content-Type", "application/json")
				.setBody("""{"modelfile":"FROM x\n","parameters":"","capabilities":$capabilities}""")
	}
}
