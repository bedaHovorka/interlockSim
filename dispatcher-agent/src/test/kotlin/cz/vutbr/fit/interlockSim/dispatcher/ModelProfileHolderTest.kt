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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelAvailability
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The per-run [ModelProfileHolder] (Issue #1531): the model-profile read leaves the example
 * constructor, runs once per run on its own thread, and every reader waits for its one result.
 */
@DisplayName("ModelProfileHolder reads the model profile once per run, off the calling thread (#1531)")
class ModelProfileHolderTest {
	private val tag = "qwen2.5:7b-instruct"
	private val measured = ModelProfileRecord(tag, "ab".repeat(32), numPredict = 2048)

	/** The bound keeps a failed assert from leaving a daemon reader spinning behind the latch. */
	private val releaseBoundMillis = 5_000L

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("start returns at once while the source is still blocked, and await gets its result")
	fun startDoesNotBlockOnASlowSource() {
		val release = CountDownLatch(1)
		val holder = ModelProfileHolder()

		holder.start(tag) {
			release.await(releaseBoundMillis, TimeUnit.MILLISECONDS)
			measured
		}

		assertThat(holder.isComplete, "complete while the source is blocked").isFalse()
		release.countDown()
		assertThat(holder.awaitBlocking()).isEqualTo(measured)
		assertThat(holder.isComplete).isTrue()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a source that throws is recorded as absent, not propagated")
	fun throwingSourceIsRecordedAbsent() {
		val holder = ModelProfileHolder()

		holder.start(tag) { error("connection refused") }

		assertThat(holder.awaitBlocking()).isEqualTo(ModelProfileRecord(tag, modelfileSha256 = null, numPredict = null))
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a source slower than the await bound is recorded as absent")
	fun sourcePastTheBoundIsRecordedAbsent() {
		val never = CountDownLatch(1)
		val holder = ModelProfileHolder(awaitBound = Duration.ofMillis(200))

		holder.start(tag) {
			never.await()
			measured
		}

		assertThat(holder.awaitBlocking()).isEqualTo(ModelProfileRecord(tag, modelfileSha256 = null, numPredict = null))
		never.countDown()
		assertThat(holder.awaitBlocking(), "a late result does not replace the recorded one")
			.isEqualTo(ModelProfileRecord(tag, modelfileSha256 = null, numPredict = null))
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a source past the await bound has timed out")
	fun sourcePastTheBoundHasTimedOut() {
		val release = CountDownLatch(1)
		val holder = ModelProfileHolder(awaitBound = Duration.ofMillis(200))

		holder.start(tag) {
			release.await(releaseBoundMillis, TimeUnit.MILLISECONDS)
			measured
		}

		try {
			assertThat(holder.awaitReplyBlocking()?.availability)
				.isEqualTo(ModelAvailability.TimedOut("the model profile read did not finish within 200 ms"))
		} finally {
			release.countDown()
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("every await of one run shares the one fetch")
	fun oneFetchPerRun() {
		val fetches = AtomicInteger()
		val source =
			ModelfileHashSource {
				fetches.incrementAndGet()
				measured
			}
		val holder = ModelProfileHolder()

		holder.start(tag, source)
		repeat(3) { assertThat(holder.awaitBlocking()).isEqualTo(measured) }

		assertThat(fetches.get(), "fetch calls").isEqualTo(1)
	}

	@Test
	@DisplayName("isStarted turns true at start, before the read has a result")
	fun isStartedTurnsTrueAtStart() {
		val release = CountDownLatch(1)
		val holder = ModelProfileHolder()
		assertThat(holder.isStarted, "before start").isFalse()

		holder.start(tag) {
			release.await(releaseBoundMillis, TimeUnit.MILLISECONDS)
			measured
		}

		assertThat(holder.isStarted, "after start").isTrue()
		assertThat(holder.isComplete, "while the source is blocked").isFalse()
		release.countDown()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the suspending await returns the same record as the blocking one")
	fun suspendingAwaitReturnsTheRecord() {
		val holder = ModelProfileHolder()
		holder.start(tag) { measured }

		assertThat(runBlocking { holder.await() }).isEqualTo(measured)
		assertThat(holder.awaitBlocking()).isEqualTo(measured)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a cancelled suspending await stops waiting at once and leaves the read running")
	fun cancelledAwaitStopsWaiting() {
		val release = CountDownLatch(1)
		val holder = ModelProfileHolder()
		holder.start(tag) {
			release.await(releaseBoundMillis, TimeUnit.MILLISECONDS)
			measured
		}

		runBlocking {
			val waiter = launch(Dispatchers.Default) { holder.await() }
			delay(100)
			val cancelledAt = System.nanoTime()
			waiter.cancelAndJoin()
			val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelledAt)
			assertThat(millis, "cancel-to-join in ms").isLessThan(1_000L)
		}
		assertThat(holder.isComplete, "the read is not cancelled with one reader").isFalse()
		release.countDown()
		assertThat(holder.awaitBlocking()).isEqualTo(measured)
	}

	@Test
	@DisplayName("a second start in the same run is rejected")
	fun secondStartIsRejected() {
		val holder = ModelProfileHolder()
		holder.start(tag) { measured }

		assertFailure { holder.start(tag) { measured } }.isInstanceOf(IllegalStateException::class)
	}

	@Test
	@DisplayName("a run that never starts a read has no profile and does not wait")
	fun neverStartedHasNoProfile() {
		val holder = ModelProfileHolder()

		assertThat(holder.awaitBlocking()).isNull()
		assertThat(runBlocking { holder.await() }).isNull()
		assertThat(holder.isStarted).isFalse()
		assertThat(holder.isComplete, "a run without a read has nothing to wait for").isTrue()
	}
}
