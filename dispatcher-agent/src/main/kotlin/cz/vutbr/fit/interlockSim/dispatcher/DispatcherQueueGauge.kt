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

import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.QueueDepth
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The queue figures the dispatcher dock shows (Issue #1624), as the last control step's sample published them.
 *
 * @property high the commands handed over to the routing thread and not yet taken; `null` for an arm without the
 *   high-level hand-off (the rule-based arms)
 * @property low the commands the step's drain took from the low-level queue (0 on an arm whose low-level queue is
 *   inline)
 * @property emergency the posts in the emergency queue before the drain; the dock shows them only when more than 0
 * @property oldestAgeSteps D − O of the oldest waiting batch, high or low, in control steps; `null` when none waits
 */
data class DockQueueFigures(
	val high: Int?,
	val low: Int,
	val emergency: Int,
	val oldestAgeSteps: Long?
)

/**
 * The queue figures of a run (Issue #1624, run JSON keys `queueDepthHighDistribution`, `queueDepthLowDistribution`,
 * `queueOldestAgeMax`): one sample per control step. A distribution maps the depth (as a string, in increasing
 * order) to the count of steps that saw it, as `drainLagDnDistribution` does. All `null` for a run without the
 * routing thread.
 *
 * Only the low-level figures ([lowDistribution], [lowOldestAgeMax]) are replay-comparable: they are taken at the
 * drain's atomic boundary, and a replay's drains take what its recording's drains took. [highDistribution] depends on
 * when the routing thread takes a batch (wall-clock thread timing) and a replay has no routing thread, so neither it
 * nor [oldestAgeMax], which includes the high part, is comparable across a replay.
 *
 * @property lowOldestAgeMax the largest D − O of the oldest batch a drain took; the low part of [oldestAgeMax], kept
 *   for the replay comparison and not written to the run JSON
 */
data class QueueDepthFigures(
	val highDistribution: Map<String, Long>?,
	val lowDistribution: Map<String, Long>?,
	val oldestAgeMax: Long?,
	val lowOldestAgeMax: Long? = null
) {
	companion object {
		/** The figures of a run without the routing thread. */
		val NOT_MEASURED = QueueDepthFigures(null, null, null)
	}
}

/**
 * The queue gauge of one context's dispatcher runtime (Issue #1624, Goal 9B SP10.8; ruling B of 2026-12-14).
 *
 * The wiring hands it the arm's queues ([attach]); the simulation thread calls [sample] once per control step, after
 * the lock-step barrier and the replay feeder, around the step's drain. The high hand-off and the emergency queue are
 * read just before the drain; the low-level queue at the drain's own atomic boundary
 * ([LowLevelCommandQueue.lastDrain]: the commands the drain took and O of the oldest batch it took, published inside
 * the drain's critical section), so a batch the routing thread posts after the high read and before the drain is
 * counted in the recording exactly as its replay, whose feeder posts it before the step, counts it (review thread 2).
 * A sample reads only published values ([RoutingHandOff.published], [LowLevelCommandQueue.lastDrain], each a count
 * and its oldest O as one value, and [EmergencyCommandQueue.waitingPosts]): single atomic loads that take no queue
 * lock and never wait. The figures are recorded and shown; no simulation, planner, translator or drain decision reads
 * them. The high figures are not replay-comparable; see [QueueDepthFigures].
 *
 * The dock reads [latest], an immutable value replaced only when it changed. The run end reads [figures] after the
 * simulation thread ended.
 *
 * @since Issue #1624 (Goal 9B SP10.8)
 */
class DispatcherQueueGauge {
	private class Sources(
		val high: RoutingHandOff?,
		val low: LowLevelCommandQueue?,
		val emergency: EmergencyCommandQueue?
	)

	@Volatile
	private var sources: Sources? = null
	private val highDepths = ConcurrentHashMap<Int, AtomicLong>()
	private val lowDepths = ConcurrentHashMap<Int, AtomicLong>()
	private val oldestAgeMax = AtomicLong(0L)
	private val lowOldestAgeMax = AtomicLong(0L)
	private val published = AtomicReference<DockQueueFigures?>(null)

	/** The last sample's figures, `null` before the first sample. Any thread. */
	val latest: DockQueueFigures? get() = published.get()

	/**
	 * Hands the gauge the arm's queues, at wiring: [high] and [low] of the routing thread (`null` on an arm without
	 * it) and the arm's [emergency] queue.
	 */
	fun attach(
		high: RoutingHandOff?,
		low: LowLevelCommandQueue?,
		emergency: EmergencyCommandQueue?
	) {
		sources = Sources(high, low, emergency)
	}

	/**
	 * Simulation thread, once per control step, around the step's [drain] (review thread 2, option a): samples the
	 * queues at the step's tick D. Before [drain] it loads the high hand-off's and the emergency queue's published
	 * values; after it, the low-level queue's [LowLevelCommandQueue.lastDrain], what that drain took at its atomic
	 * boundary. When [drain] did not drain the low-level queue (a closed routing run, or no drain given), the low
	 * figure is the queue's published depth after [drain] instead. No lock, no wait.
	 */
	fun sample(
		tick: Long,
		drain: () -> Unit = {}
	) {
		val current = sources
		if (current == null) {
			drain()
			return
		}
		// One load per queue: a count and its O always come from the same publication (review thread 4).
		val high = current.high?.published
		val emergency = current.emergency?.waitingPosts ?: 0
		val drainsBefore = current.low?.lastDrain?.number
		drain()
		val low = current.low?.let { queue -> drainedOrWaiting(queue, drainsBefore) }
		val lowAge = low?.ageAt(tick)
		val age = listOfNotNull(high?.ageAt(tick), lowAge).maxOrNull()
		if (high != null) highDepths.computeIfAbsent(high.count) { AtomicLong() }.incrementAndGet()
		if (low != null) lowDepths.computeIfAbsent(low.count) { AtomicLong() }.incrementAndGet()
		if (age != null) oldestAgeMax.accumulateAndGet(age, ::maxOf)
		if (lowAge != null) lowOldestAgeMax.accumulateAndGet(lowAge, ::maxOf)
		val figures = DockQueueFigures(high?.count, low?.count ?: 0, emergency, age)
		if (published.get() != figures) published.set(figures)
	}

	/** What the drain of this step took from [queue], or its waiting depth when no drain ran since [drainsBefore]. */
	private fun drainedOrWaiting(
		queue: LowLevelCommandQueue,
		drainsBefore: Long?
	): QueueDepth {
		val drained = queue.lastDrain
		return if (drained.number != drainsBefore) drained.depth else queue.published
	}

	/** D − O of the oldest waiting batch at tick [tick], `null` when nothing waits. */
	private fun QueueDepth.ageAt(tick: Long): Long? =
		if (count > 0) (tick - oldestObservedTick).coerceAtLeast(0L) else null

	/** The run's figures; [QueueDepthFigures.NOT_MEASURED] for a run without the routing thread or with no sample. */
	fun figures(): QueueDepthFigures {
		val current = sources
		if (current == null || (current.high == null && current.low == null) || published.get() == null) {
			return QueueDepthFigures.NOT_MEASURED
		}
		return QueueDepthFigures(
			highDistribution = current.high?.let { distribution(highDepths) },
			lowDistribution = current.low?.let { distribution(lowDepths) },
			oldestAgeMax = oldestAgeMax.get(),
			lowOldestAgeMax = current.low?.let { lowOldestAgeMax.get() }
		)
	}

	private fun distribution(depths: Map<Int, AtomicLong>): Map<String, Long> =
		depths.toSortedMap().entries.associateTo(LinkedHashMap()) { (depth, steps) -> depth.toString() to steps.get() }
}

/** [this] with the run's queue [figures] (Issue #1624): the three schema-51 keys, `null` when not measured. */
fun DispatcherRunSnapshot.withQueueDepths(figures: QueueDepthFigures): DispatcherRunSnapshot =
	copy(
		queueDepthHighDistribution = figures.highDistribution,
		queueDepthLowDistribution = figures.lowDistribution,
		queueOldestAgeMax = figures.oldestAgeMax
	)
