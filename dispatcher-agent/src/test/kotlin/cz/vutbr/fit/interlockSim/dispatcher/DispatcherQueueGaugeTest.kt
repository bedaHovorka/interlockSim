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
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import org.junit.jupiter.api.Test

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
	) = handOff.handOverCycle(tick, trains.map { DispatchDecision.ApproveTrain(it) }, ActionAuthor.LLM, "")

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
}
