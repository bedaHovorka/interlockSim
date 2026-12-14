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
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
	) = handOff.handOverCycle(tick, trains.map { DispatchDecision.ApproveTrain(it) }, ActionAuthor.LLM, "")

	@Test
	fun `an empty hand-off publishes nothing waiting`() {
		assertThat(handOff.waitingCommands).isEqualTo(0)
		assertThat(handOff.oldestObservedTick).isEqualTo(RoutingInbox.NONE)
	}

	@Test
	fun `the counters follow the head batch through hand-overs and takes`() {
		handOver(4L, "T1", "T2")
		handOver(6L, "T3")

		assertThat(handOff.waitingCommands, name = "after two hand-overs").isEqualTo(3)
		assertThat(handOff.oldestObservedTick, name = "O of the first batch").isEqualTo(4L)

		inbox.take()

		assertThat(handOff.waitingCommands, name = "after one take").isEqualTo(1)
		assertThat(handOff.oldestObservedTick, name = "O of the next head").isEqualTo(6L)

		inbox.take()

		assertThat(handOff.waitingCommands, name = "after both takes").isEqualTo(0)
		assertThat(handOff.oldestObservedTick).isEqualTo(RoutingInbox.NONE)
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

		assertThat(handOff.waitingCommands).isEqualTo(2)
		assertThat(handOff.oldestObservedTick).isEqualTo(8L)
	}
}
