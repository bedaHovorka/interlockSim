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
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The queue gauge of the dispatcher dock and the run JSON (Issue #1624, ruling D5-D7): one sample per control step,
 * taken before the drain from the queues' published counters.
 */
class DispatcherQueueGaugeTest {
	private val handOff = RoutingHandOff()
	private val low = LowLevelCommandQueue()
	private val emergency = EmergencyCommandQueue { 0L }

	private fun handOver(
		tick: Long,
		vararg trains: String
	) = handOff.handOverCycle(tick, trains.map { HighLevelCommand.ApproveTrain(it) }, ActionAuthor.LLM, "")

	private fun postLow(
		observedTick: Long,
		vararg trains: String
	) = low.post(
		LowLevelBatch(1L, observedTick, observedTick, trains.map { LowLevelCommand.AdmitTrain(it, ActionAuthor.LLM, 0L) })
	)

	@Test
	fun `a gauge with no sample publishes nothing and records no figure`() {
		val gauge = DispatcherQueueGauge()

		assertThat(gauge.latest).isNull()
		assertThat(gauge.figures()).isEqualTo(QueueDepthFigures.NOT_MEASURED)
	}

	@Test
	fun `a routed sample publishes high, low, the emergency posts and the oldest age in steps`() {
		val gauge = DispatcherQueueGauge()
		gauge.attach(handOff, low, emergency)
		handOver(3L, "T1", "T2")
		postLow(5L, "T3")
		emergency.post(LowLevelCommand.EmergencyHold("T4", ActionAuthor.EMERGENCY_SYSTEM, 0L))

		gauge.sample(tick = 9L)

		assertThat(gauge.latest).isEqualTo(DockQueueFigures(high = 2, low = 1, emergency = 1, oldestAgeSteps = 6L))
	}

	@Test
	fun `the run figures are the per-step depth distributions and the largest oldest age`() {
		val gauge = DispatcherQueueGauge()
		gauge.attach(handOff, low, emergency)
		gauge.sample(tick = 1L)
		handOver(1L, "T1")
		gauge.sample(tick = 2L)
		postLow(1L, "T2", "T3")
		gauge.sample(tick = 4L)
		low.drain()
		gauge.sample(tick = 5L)

		val figures = gauge.figures()

		assertThat(figures.highDistribution!!.entries.map { it.toPair() }).containsExactly("0" to 1L, "1" to 3L)
		assertThat(figures.lowDistribution!!.entries.map { it.toPair() }).containsExactly("0" to 3L, "2" to 1L)
		assertThat(figures.oldestAgeMax, name = "the high batch at step 5, observed at 1").isEqualTo(4L)
	}

	@Test
	fun `a routed run in which nothing ever waited records the oldest age 0, not null`() {
		val gauge = DispatcherQueueGauge()
		gauge.attach(handOff, low, emergency)
		gauge.sample(tick = 1L)
		gauge.sample(tick = 2L)

		assertThat(gauge.figures().oldestAgeMax, name = "measured, nothing waited").isEqualTo(0L)
	}

	@Test
	fun `an arm without the routing thread shows low 0 and records no queue figure`() {
		val gauge = DispatcherQueueGauge()
		gauge.attach(high = null, low = null, emergency = emergency)

		gauge.sample(tick = 7L)

		assertThat(gauge.latest).isEqualTo(DockQueueFigures(high = null, low = 0, emergency = 0, oldestAgeSteps = null))
		assertThat(gauge.figures()).isEqualTo(QueueDepthFigures.NOT_MEASURED)
	}

	@Test
	fun `the published value is replaced only when it changed`() {
		val gauge = DispatcherQueueGauge()
		gauge.attach(handOff, low, emergency)
		gauge.sample(tick = 1L)
		val first = gauge.latest

		gauge.sample(tick = 2L)

		assertThat(gauge.latest === first, name = "same instance").isEqualTo(true)
	}

	/**
	 * Review thread 2 (option a): the low figures are taken at the drain's atomic boundary, so a recording and its
	 * replay agree even when the routing thread posts a batch after the high sample and before the drain. Latched:
	 * the "routing thread" posts only once the step is past the old sample point, and the drain waits for the post.
	 * The replay's feeder posts the same batch before the sample, as `RoutedReplayFeeder` does.
	 */
	@Test
	fun `a batch posted between the sample point and the drain gives the recording the replay's low figures`() {
		val batch =
			LowLevelBatch(1L, 3L, 3L, listOf("T1", "T2").map { LowLevelCommand.AdmitTrain(it, ActionAuthor.LLM, 0L) })
		val recorded = DispatcherQueueGauge()
		val recordedLow = LowLevelCommandQueue()
		recorded.attach(RoutingHandOff(), recordedLow, emergency = null)
		val pastSamplePoint = CountDownLatch(1)
		val posted = CountDownLatch(1)
		val routingThread =
			thread(name = "routing-thread", isDaemon = true) {
				pastSamplePoint.await()
				recordedLow.post(batch)
				posted.countDown()
			}
		recorded.sample(tick = 5L) {
			pastSamplePoint.countDown()
			check(posted.await(10, TimeUnit.SECONDS)) { "the routing thread did not post" }
			recordedLow.drain()
		}
		routingThread.join(TimeUnit.SECONDS.toMillis(10))
		val replayed = DispatcherQueueGauge()
		val replayedLow = LowLevelCommandQueue()
		replayed.attach(RoutingHandOff(), replayedLow, emergency = null)
		replayedLow.post(batch)
		replayed.sample(tick = 5L) { replayedLow.drain() }

		val recordedFigures = recorded.figures()
		assertThat(recordedFigures.lowDistribution, name = "recorded low depths")
			.isEqualTo(replayed.figures().lowDistribution)
		assertThat(recordedFigures.lowDistribution, name = "the drain took 2 commands").isEqualTo(mapOf("2" to 1L))
		assertThat(recordedFigures.lowOldestAgeMax, name = "recorded low oldest age")
			.isEqualTo(replayed.figures().lowOldestAgeMax)
		assertThat(recordedFigures.lowOldestAgeMax, name = "D - O of the batch taken").isEqualTo(2L)
		assertThat(recorded.latest?.low, name = "the dock's low figure").isEqualTo(2)
	}
}
