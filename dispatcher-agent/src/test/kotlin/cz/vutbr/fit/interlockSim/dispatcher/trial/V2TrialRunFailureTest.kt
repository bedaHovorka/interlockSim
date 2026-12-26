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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch

/**
 * A trial run that fails is never taken as a good one (Issue #1630 review): the corpus rebuild throws on any failure
 * of its scripted run, whatever cycles it reached, and a trial carries its run's failure, so the live check can mark
 * it ([OllamaForwarding.rerunReason]).
 */
@DisplayName("A failed V2 trial run is never accepted (Issue #1630)")
class V2TrialRunFailureTest : DispatcherKoinTestBase() {
	private val release = CountDownLatch(1)

	@AfterEach
	fun releaseBackend() = release.countDown()

	/** Answers the scripted run until [blockAtTick], then blocks there past the run's wait bound. */
	private fun blockingAt(blockAtTick: Long): (V2TrialRun) -> ModelBackend =
		{ run ->
			val script = CorpusScript(run)
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String {
					if (turn.tick >= blockAtTick) release.await()
					return script.chat(turn)
				}
			}
		}

	@Test
	fun `a rebuild whose scripted run failed after some cycles throws`() {
		assertFailure {
			V2TrialCorpus.rebuild(HORIZON_SECONDS, waitBoundSeconds = 1L, script = blockingAt(BLOCK_AT_TICK)) {
				it.tracked()
			}
		}.isInstanceOf<IllegalStateException>().given {
			assertThat(it.message).isEqualTo("The scripted run failed")
			assertThat(it.cause, name = "the run's own failure").isNotNull()
		}
	}

	@Test
	fun `a trial whose run failed after the target step carries the run's failure`() {
		val entry = V2TrialCorpus.load().minBy { it.step }
		// The model blocks at the target step past the wait bound: the lock-step ends the run with a failure.
		val blocked =
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String {
					release.await()
					return CorpusScript.DONE_REPLY
				}
			}

		val record = V2TrialRunner(waitBoundSeconds = 1L, track = { it.tracked() }).trial(entry, blocked)

		assertThat(record.runFailure, name = "the run's failure").isNotNull()
	}

	private companion object {
		const val HORIZON_SECONDS = 60L
		const val BLOCK_AT_TICK = 5L
	}
}
