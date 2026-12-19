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
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A model call still in flight when the run ends (the live V2 trial: the agent's request timed out, the forwarded
 * Ollama call behind the model server did not) must not fail the model server's shutdown: [V2TrialRun.start] ends
 * the call and returns the run's own failure instead of throwing `Gave up waiting for queue to shut down`.
 */
@DisplayName("A model call in flight at the end of a V2 trial run does not fail the shutdown (Issue #1630)")
class V2TrialRunShutdownTest : DispatcherKoinTestBase() {
	private val release = CountDownLatch(1)

	@AfterEach
	fun releaseBackend() = release.countDown()

	@Test
	fun `a model call in flight at the run end is ended and the run's failure is returned`() {
		val interrupted = CountDownLatch(1)
		val backend =
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String {
					try {
						release.await()
					} catch (e: InterruptedException) {
						interrupted.countDown()
						throw e
					}
					return CorpusScript.DONE_REPLY
				}
			}
		// A wait bound of 1 s ends the run at the first cycle while its model call still blocks.
		val run = V2TrialRun(END_TIME_SECONDS, backend, waitBoundSeconds = 1L, track = { it.tracked() })

		val failure = run.start()

		assertThat(failure, name = "the run's own failure").isNotNull()
		assertThat(interrupted.await(1, TimeUnit.SECONDS), name = "the blocked model call was ended").isTrue()
	}

	private companion object {
		const val END_TIME_SECONDS = 600L
	}
}
