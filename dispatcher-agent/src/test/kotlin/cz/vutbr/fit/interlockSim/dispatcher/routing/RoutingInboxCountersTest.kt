/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.QueueDepth
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The published counters of the high-level hand-off (Issue #1624, ruling D5, test 3): the commands handed over and
 * not yet taken by the routing thread, and the observed tick O of the oldest such batch. A batch the routing thread
 * holds is no longer waiting.
 */
@Timeout(30, unit = TimeUnit.SECONDS)
class RoutingInboxCountersTest {
	private val handOff = RoutingHandOff()
	private val inbox = handOff.openRun()

	private fun handOver(
		tick: Long,
		vararg trains: String
	) = handOff.handOverCycle(tick, trains.map { HighLevelCommand.ApproveTrain(it) }, ActionAuthor.LLM, "")

	@Test
	fun `an empty hand-off publishes nothing waiting`() {
		assertThat(handOff.published).isEqualTo(QueueDepth.EMPTY)
	}

	@Test
	fun `the counters follow the head batch through hand-overs and takes`() {
		handOver(4L, "T1", "T2")
		handOver(6L, "T3")

		assertThat(handOff.published, name = "after two hand-overs, O of the first batch").isEqualTo(QueueDepth.of(3, 4L))

		inbox.take()

		assertThat(handOff.published, name = "after one take, O of the next head").isEqualTo(QueueDepth.of(1, 6L))

		inbox.take()

		assertThat(handOff.published, name = "after both takes").isEqualTo(QueueDepth.EMPTY)
	}

	@Test
	fun `a take that waits for a hand-over ends with the counters of the queue left behind`() {
		val taking = CountDownLatch(1)
		val taken = CountDownLatch(1)
		val taker =
			thread(name = "routing-taker", isDaemon = true) {
				taking.countDown()
				inbox.take()
				taken.countDown()
			}
		taking.await()
		handOver(5L, "T1")
		assertThat(taken.await(10, TimeUnit.SECONDS), name = "the waiting take got the batch").isTrue()
		taker.join(TimeUnit.SECONDS.toMillis(10))
		handOver(8L, "T2", "T3")

		assertThat(handOff.published).isEqualTo(QueueDepth.of(2, 8L))
	}

	/**
	 * Review thread 6: a take dequeues and publishes in one critical section, so a hand-over racing it never
	 * publishes a count that still holds the taken batch beside the next head's O. Every batch holds one command and
	 * is observed at its own index k, so right after the hand-over of batch k (no later hand-over yet, the putter
	 * being the only one) a true depth is empty or ends at k: O + count - 1 == k. A count that still holds a taken
	 * batch ends at k + 1.
	 */
	@Test
	fun `a take racing hand-overs never publishes a count that holds the taken batch`() {
		val handOvers = 200_000
		val failure = AtomicReference<Throwable?>(null)
		val taker =
			thread(name = "routing-taker", isDaemon = true) {
				try {
					repeat(handOvers) { inbox.take() }
				} catch (e: InterruptedException) {
					Thread.currentThread().interrupt()
				} catch (e: Throwable) {
					failure.compareAndSet(null, e)
				}
			}
		var torn: Pair<Long, QueueDepth>? = null
		for (k in 1L..handOvers) {
			handOver(k, "T$k")
			val depth = handOff.published
			if (torn == null && depth != QueueDepth.EMPTY && depth.oldestObservedTick + depth.count - 1 != k) {
				torn = k to depth
			}
		}
		taker.join(TimeUnit.SECONDS.toMillis(20))
		taker.interrupt()

		failure.get()?.let { throw it }
		assertThat(torn, name = "a depth published right after hand-over k that does not end at k").isNull()
	}
}
