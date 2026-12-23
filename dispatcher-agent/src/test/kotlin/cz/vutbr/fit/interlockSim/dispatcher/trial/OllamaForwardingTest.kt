/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/**
 * The R50 rerun rule of the live V2 trial sets (Issue #1630 review): a trial is rerun for an infrastructure failure
 * before any model output only. After the model answered, a later failure (an HTTP error on a later turn, the run's
 * own failure) keeps the trial and is noted. The live Ollama is a [MockWebServer] here.
 */
@DisplayName("A live V2 trial is rerun only for an infrastructure failure before model output (Issue #1630)")
class OllamaForwardingTest {
	private val ollama = MockWebServer().apply { start() }
	private val client = OllamaForwarding.newClient()
	private val entry = CorpusEntry("cervenyUjezdAI", CorpusScript.SCRIPT_ID, 0L, 4L, 8.0, "no_op", "0")

	@AfterEach
	fun stop() {
		client.close()
		ollama.shutdown()
	}

	private fun turn(n: Int) = ChatTurn(entry.step, "cycle", n, """{"messages":[]}""", "cycle")

	private fun trial(runFailure: String? = null) = TrialRecord(entry, true, emptyList(), runFailure = runFailure)

	@Test
	fun `an HTTP failure after the model answered keeps the trial and notes the failure`() {
		ollama.enqueue(MockResponse().setResponseCode(200).setBody(CorpusScript.DONE_REPLY))
		ollama.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
		val forwarding = OllamaForwarding(ollama.url("/").toString(), TIMEOUT_SECONDS, client)

		forwarding.chat(turn(0))
		forwarding.chat(turn(1))

		assertThat(forwarding.answered, name = "answered").isTrue()
		assertThat(forwarding.rerunReason(trial()), name = "rerun reason").isNull()
		assertThat(forwarding.failureAfterOutput, name = "noted failure").isNotNull()
	}

	@Test
	fun `an HTTP failure before any model output reruns the trial`() {
		ollama.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
		val forwarding = OllamaForwarding(ollama.url("/").toString(), TIMEOUT_SECONDS, client)

		forwarding.chat(turn(0))

		assertThat(forwarding.rerunReason(trial()), name = "rerun reason").isNotNull()
	}

	@Test
	fun `a reply that misses the response deadline is a transport failure before output - the trial is rerun`() {
		ollama.enqueue(
			MockResponse().setResponseCode(200).setBody(CorpusScript.DONE_REPLY).setHeadersDelay(STALL_SECONDS, TimeUnit.SECONDS)
		)
		val forwarding = OllamaForwarding(ollama.url("/").toString(), 1L, client)

		forwarding.chat(turn(0))

		assertThat(forwarding.answered, name = "answered").isFalse()
		assertThat(forwarding.failureBeforeOutput.orEmpty(), name = "failure").contains("transport")
		assertThat(forwarding.rerunReason(trial()), name = "rerun reason").isNotNull()
	}

	@Test
	fun `a run failure reruns the trial only before model output`() {
		val silent = OllamaForwarding(ollama.url("/").toString(), TIMEOUT_SECONDS, client)
		assertThat(silent.rerunReason(trial("lock-step bound")), name = "before output").isNotNull()

		ollama.enqueue(MockResponse().setResponseCode(200).setBody(CorpusScript.DONE_REPLY))
		val answered = OllamaForwarding(ollama.url("/").toString(), TIMEOUT_SECONDS, client)
		answered.chat(turn(0))
		assertThat(answered.rerunReason(trial("lock-step bound")), name = "after output").isNull()
	}

	private companion object {
		const val TIMEOUT_SECONDS = 30L
		const val STALL_SECONDS = 5L
	}
}
