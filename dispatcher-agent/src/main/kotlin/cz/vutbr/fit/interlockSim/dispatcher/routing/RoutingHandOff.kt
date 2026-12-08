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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * One decision of a cycle with its attribution: the author, the reason, the run JSON's tick index and the id the
 * outcome channel names it by (the same [CommandCorrelationMap.CommandAndTick] the old path registered).
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
data class RoutedDecision(
	val decision: DispatchDecision,
	val correlation: CommandCorrelationMap.CommandAndTick
)

/**
 * One dispatcher cycle handed to the routing thread (command-model ADR part 1 §1, requirement 3): every
 * decision the cycle made, in the order it made them, observed at tick [observedTick] (O).
 *
 * @property cycleId the hand-off's own cycle number, 1 for the first batch; the stamps' cycle id
 * @property observedTick O, the tick of the snapshot the cycle read
 * @property entries the decisions, actuator-tool emissions first, then the returned batch
 * @since Issue #1481 (Goal 9B SP5.8)
 */
data class HighLevelCycleBatch(
	val cycleId: Long,
	val observedTick: Long,
	val entries: List<RoutedDecision>
)

/**
 * The high-level hand-off of the LLM arm (command-model ADR part 1 §1): the cross-thread delivery of one cycle's
 * decisions, as one batch, from the dispatcher thread to the routing thread. That is all it does.
 *
 * - **Collect.** During a cycle the actuator tools post through [postAll] (this is the
 *   [DecisionPoster] `KoogAgentFactory` installs); nothing leaves the hand-off yet.
 * - **Hand over.** At the end of the cycle the dispatcher thread calls [handOverCycle] with the cycle's returned
 *   decisions and its observed tick O. The collected and the returned decisions go over as one
 *   [HighLevelCycleBatch]. The call never blocks: the queue is unbounded.
 * - **Take.** The routing thread blocks in [RoutingInbox.take] until a batch arrives. Only the routing thread
 *   blocks, never the dispatcher thread and never the simulation thread.
 * - **Per run.** The hand-off itself lives as long as its context (the actuator tools captured it), but its
 *   state is per run: [openRun], called when a run's routing thread is created, drops whatever an earlier run
 *   left behind (collected emissions, batches nobody took), restarts the cycle and command counters and gives
 *   the new routing thread an inbox of its own. A routing thread of an earlier run still blocked on its old
 *   inbox never takes a batch of the new run.
 *
 * A [DispatchDecision.NoAction] is not an action and is not handed over; a cycle with nothing else hands nothing
 * over. Every decision gets a fresh [CommandId] and the tick index [tickIndexSource] gives at post time, so its
 * outcome is attributed exactly as the old `ActuatorCommandQueue` path attributed it.
 *
 * @param tickIndexSource the run JSON's tick index of the current cycle (the correlation cycle in production)
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutingHandOff(
	private val tickIndexSource: () -> Long = { 0L }
) : DecisionPoster {
	private val lock = Any()
	private val collected = mutableListOf<RoutedDecision>()
	private var batches = LinkedBlockingQueue<HighLevelCycleBatch>()
	private val commandIds = AtomicLong(0L)
	private val cycleIds = AtomicLong(0L)

	/**
	 * Opens a new run (Issue #1481, fix round 1): drops the collected decisions and the batches handed over and
	 * not taken, restarts the cycle and command counters at 0, and returns the inbox the run's routing thread
	 * takes from. Every later hand-over goes to that inbox, until the next [openRun].
	 */
	fun openRun(): RoutingInbox =
		synchronized(lock) {
			collected.clear()
			commandIds.set(0L)
			cycleIds.set(0L)
			batches = LinkedBlockingQueue()
			RoutingInbox(batches)
		}

	/** Collects [decisions] for the cycle in progress; always accepted (the hand-off is unbounded). */
	override fun postAll(
		decisions: List<DispatchDecision>,
		author: ActionAuthor,
		reason: String
	): Boolean {
		if (decisions.isEmpty()) return true
		val tickIndex = tickIndexSource()
		synchronized(lock) {
			for (decision in decisions) {
				val id = CommandId(commandIds.incrementAndGet())
				val correlation = CommandCorrelationMap.CommandAndTick(id, tickIndex, author, reason)
				collected += RoutedDecision(decision, correlation)
			}
		}
		return true
	}

	/**
	 * Hands the cycle over: the collected decisions, then [decisions] (the cycle's returned batch, by [author] for
	 * [reason]), observed at [observedTick]. Returns the batch, or `null` when the cycle has no action.
	 */
	fun handOverCycle(
		observedTick: Long,
		decisions: List<DispatchDecision>,
		author: ActionAuthor,
		reason: String
	): HighLevelCycleBatch? {
		postAll(decisions, author, reason)
		val entries =
			synchronized(lock) {
				collected.toList().also { collected.clear() }
			}.filterNot { it.decision is DispatchDecision.NoAction }
		if (entries.isEmpty()) return null
		return synchronized(lock) {
			HighLevelCycleBatch(cycleIds.incrementAndGet(), observedTick, entries).also { batches.put(it) }
		}
	}

	/** Drops the collected decisions of a cycle that is discarded (the run stopped while it was in flight). */
	fun discardCycle() {
		synchronized(lock) { collected.clear() }
	}

	/** The number of batches of the current run handed over and not yet taken; a hint only. */
	fun pendingBatches(): Int = synchronized(lock) { batches.size }
}

/**
 * The batches of one run of a [RoutingHandOff] ([RoutingHandOff.openRun]): what that run's routing thread takes.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutingInbox internal constructor(
	private val batches: LinkedBlockingQueue<HighLevelCycleBatch>
) {
	/** Routing thread only: the next batch, waiting until one arrives. */
	fun take(): HighLevelCycleBatch = batches.take()
}
