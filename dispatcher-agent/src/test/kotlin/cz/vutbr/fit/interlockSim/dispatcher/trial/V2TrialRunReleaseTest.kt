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

import assertk.all
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsOnly
import assertk.assertions.hasMessage
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch

/**
 * A finished trial run releases its context (Issue #1807): its creator closes it, so at most one context is open at a
 * time and the test base never tracks one. A run that runs out of memory is named as that, never as a step it did not
 * reach. No heap or garbage-collector assertion: the contexts are watched through [ReleaseSpy].
 */
@DisplayName("A finished V2 trial run releases its context and names an OutOfMemoryError (Issue #1807)")
class V2TrialRunReleaseTest : DispatcherKoinTestBase() {
	private val spy = ReleaseSpy()
	private val entries =
		V2TrialCorpus
			.load()
			.sortedBy { it.step }
			.distinctBy { it.step }
			.take(TRIALS)

	@Test
	fun `each trial and its replay close their context before the next one opens`() {
		val runner = V2TrialRunner(track = spy)

		entries.forEach { runner.replay(runner.trial(it, NoCalls)) }

		spy.assertReleased(expected = 2 * TRIALS)
		assertThat(trackedContextCount, name = "contexts the test base tracks").isEqualTo(0)
	}

	@Test
	fun `a trial whose run failed releases its context`() {
		val release = CountDownLatch(1)
		val blocked =
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String {
					release.await()
					return CorpusScript.DONE_REPLY
				}
			}
		val runner = V2TrialRunner(waitBoundSeconds = 1L, track = spy)

		try {
			repeat(2) { runner.trial(entries.first(), blocked) }
		} finally {
			release.countDown()
		}

		spy.assertReleased(expected = 2)
	}

	@Test
	fun `a corpus rebuild releases its context`() {
		repeat(2) { V2TrialCorpus.rebuild(SHORT_HORIZON_SECONDS, track = spy) }

		spy.assertReleased(expected = 2)
	}

	@Test
	fun `an OutOfMemoryError of a model call ends the trial as one, naming the tick and the thread`() {
		val entry = entries.first()
		val outOfMemory =
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String = throw OutOfMemoryError("Java heap space")
			}

		assertFailure { V2TrialRunner(waitBoundSeconds = 1L, track = spy).trial(entry, outOfMemory) }
			.isInstanceOf<OutOfMemoryError>()
			.all {
				messageContains("tick ${entry.step}")
				messageContains("thread v2-trial-model-call")
				messageContains("Java heap space")
			}
		spy.assertReleased(expected = 1)
	}

	@Test
	fun `an OutOfMemoryError in the cycle's own handling ends the run as one`() {
		val run = V2TrialRun(SHORT_HORIZON_SECONDS, NoCalls, waitBoundSeconds = 1L, track = spy)
		run.onCycle = { _, _ -> throw OutOfMemoryError("Java heap space") }

		assertFailure { run.use { it.start() } }.isInstanceOf<OutOfMemoryError>().messageContains("tick ")
		spy.assertReleased(expected = 1)
	}

	@Test
	fun `an OutOfMemoryError in a cause chain is found`() {
		val outOfMemory = OutOfMemoryError("Java heap space")

		val found = V2TrialRun.outOfMemoryIn(IllegalStateException("run", RuntimeException("cycle", outOfMemory)))

		assertThat(listOf(found)).containsOnly(outOfMemory)
		assertThat(listOfNotNull(V2TrialRun.outOfMemoryIn(IllegalStateException("run")))).hasSize(0)
	}

	@Test
	fun `an OutOfMemoryError suppressed by a failed teardown is found`() {
		val outOfMemory = OutOfMemoryError("Java heap space")
		val teardown = RuntimeException("run end failed").apply { addSuppressed(outOfMemory) }

		val found = V2TrialRun.outOfMemoryIn(teardown)

		assertThat(listOf(found)).containsOnly(outOfMemory)
	}

	@Test
	fun `an OutOfMemoryError in a suppression cycle is found without looping`() {
		val outOfMemory = OutOfMemoryError("Java heap space")
		val teardown = RuntimeException("teardown").apply { addSuppressed(outOfMemory) }
		outOfMemory.initCause(teardown)

		val found = V2TrialRun.outOfMemoryIn(teardown)

		assertThat(listOf(found)).containsOnly(outOfMemory)
	}

	/** Answers the judged cycle with a text end and no call. */
	private object NoCalls : ModelBackend {
		override fun chat(turn: ChatTurn): String = CorpusScript.DONE_REPLY
	}

	@Test
	fun `a construction that fails releases the context it already made`() {
		val opened = mutableListOf<DefaultSimulationContext>()

		assertFailure {
			V2TrialRun(
				SHORT_HORIZON_SECONDS,
				NoCalls,
				track = { context ->
					opened += context
					throw IllegalStateException("wiring refused")
				}
			)
		}.hasMessage("wiring refused")

		assertThat(
			opened.single().scope.closed,
			name = "the context of a failed construction is closed"
		).isTrue()
	}

	private companion object {
		const val TRIALS = 3
		const val SHORT_HORIZON_SECONDS = 20L
	}
}
