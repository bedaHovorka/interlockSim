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
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.QueueDepth
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster
import cz.vutbr.fit.interlockSim.dispatcher.EndedRunRefusals
import cz.vutbr.fit.interlockSim.dispatcher.RunHandOff
import cz.vutbr.fit.interlockSim.dispatcher.isDecisionFamily
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One command of a cycle with its attribution: the author, the reason, the run JSON's tick index and the id the
 * outcome channel names it by (the same [CommandCorrelationMap.CommandAndTick] the old path registered).
 *
 * The hand-off carries the [HighLevelCommand] (Issue #1588, ruling of the traffic-simulation-expert): a V2 tool
 * posts its command as it is ([RoutingHandOff.postCommands]), and a V1 producer posts its commands of the decision
 * family. [decision] is the view the applier's per-decision path runs: the [command] when it belongs to the V1
 * decision family ([isDecisionFamily]); `null` for a V2 command, which the drain carries out through the fail-closed
 * executor alone. Every parent has a command since the decision type retired (Issue #1634).
 *
 * @property command the high-level command
 * @property v2Call the V2 tool call a V2 tool posted as a V1 [decision] (Issue #1630: V2's `approve_train` reuses
 *   the V1 tool), as the model made it, so an operator reject names the call; `null` for a V1 producer's decision
 *   and for a V2 command, whose call is its [command]'s
 * @since Issue #1481 (Goal 9B SP5.8)
 */
data class RoutedDecision(
	val command: HighLevelCommand,
	val correlation: CommandCorrelationMap.CommandAndTick,
	val v2Call: String? = null
) {
	/** The [command] when the applier's per-decision path carries it out, `null` for a V2 command. */
	val decision: HighLevelCommand? get() = command.takeIf { it.isDecisionFamily() }
}

/**
 * One dispatcher cycle handed to the routing thread (command-model ADR part 1 §1, requirement 3): every
 * decision the cycle made, in the order it made them, observed at tick [observedTick] (O).
 *
 * @property cycleId the hand-off's own cycle number, 1 for the first batch; the stamps' cycle id, shared with the
 *   cycle's emergency posts ([RoutingHandOff.claimEmergencyCycle])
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
 * - **One run** (Issue #1585 PR 2, closing #1571). The hand-off is scoped to its context and one context runs once
 *   (owner ruling R43), so the run identity is the context and no run token is needed. [openRun], called when the
 *   run's routing thread is created, gives that routing thread its inbox, once; a second [openRun] throws. When
 *   the run ends ([endRun]: the routing run closes, or the context's [DispatcherRuntime][cz.vutbr.fit.interlockSim
 *   .dispatcher.DispatcherRuntime] stops) the hand-off refuses every later post and hand-over, counts it in
 *   [refusedPosts] and logs it, so a late cycle of a driver that outlived its run is dropped.
 *
 * - **Emergency cycle** (Issue #1639 review, traffic-simulation-expert ruling; #1484 convention). An emergency a V2
 *   tool posts carries its own cycle's id and stamps: the dispatcher thread names the cycle's observed tick O
 *   ([beginCycle]) before the planner runs, and the cycle's first emergency post reserves the next cycle id
 *   ([claimEmergencyCycle]). [handOverCycle] gives the cycle's batch that reserved id, or mints one when none was
 *   reserved; every hand-over and [discardCycle] ends the cycle, so a reserved id is never used twice.
 *
 * A [HighLevelCommand.NoOp] is not an action and is not handed over; a cycle with nothing else hands nothing
 * over. Every decision gets a fresh [CommandId] and the tick index [tickIndexSource] gives at post time, so its
 * outcome is attributed exactly as the old `ActuatorCommandQueue` path attributed it.
 *
 * @param tickIndexSource the run JSON's tick index of the current cycle (the correlation cycle in production)
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutingHandOff(
	private val tickIndexSource: () -> Long = { 0L }
) : DecisionPoster,
	RunHandOff {
	private val lock = Any()
	private val collected = mutableListOf<RoutedDecision>()
	private val inbox = RoutingInbox()
	private var opened = false
	private val endedRun = EndedRunRefusals("routing hand-off")
	private val commandIds = AtomicLong(0L)
	private val cycleIds = AtomicLong(0L)

	/** O of the cycle in progress ([beginCycle]); `null` between cycles. Under [lock]. */
	private var cycleObservedTick: Long? = null

	/** The id an emergency post of the cycle in progress reserved ([claimEmergencyCycle]), or `null`. Under [lock]. */
	private var reservedCycleId: Long? = null

	override val isRunEnded: Boolean get() = endedRun.ended

	override val refusedPosts: Long get() = endedRun.count

	/**
	 * Opens the run (Issue #1481; once only since Issue #1585): returns the inbox the run's routing thread takes
	 * from.
	 *
	 * @throws IllegalStateException on a second call: one context runs once (owner ruling R43).
	 */
	fun openRun(): RoutingInbox =
		synchronized(lock) {
			check(!opened) { "A routing hand-off opens one run: one simulation context runs once (Issue #1585)" }
			opened = true
			inbox
		}

	/** Ends the run (Issue #1585): drops the collected decisions; every later post and hand-over is refused. */
	override fun endRun() {
		synchronized(lock) {
			endedRun.end()
			collected.clear()
		}
	}

	/**
	 * Collects [decisions] for the cycle in progress; accepted until the run has ended (the hand-off is unbounded),
	 * then refused (`false`), counted and logged.
	 */
	override fun postAll(
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String
	): Boolean = collect(decisions, author, reason) { null }

	/**
	 * Collects [decisions] a V2 tool posted in their V1 form (Issue #1630: V2's `approve_train` reuses the V1 tool),
	 * each with the V2 call [callOf] names ([RoutedDecision.v2Call]), by [author]; otherwise as [postAll].
	 */
	fun postV2Decisions(
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		callOf: (HighLevelCommand) -> String?
	): Boolean = collect(decisions, author, "", callOf)

	private fun collect(
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String,
		callOf: (HighLevelCommand) -> String?
	): Boolean {
		if (decisions.isEmpty()) return true
		val tickIndex = tickIndexSource()
		synchronized(lock) {
			if (endedRun.ended) {
				endedRun.refuse(decisions.size, author)
				return false
			}
			for (decision in decisions) {
				val id = CommandId(commandIds.incrementAndGet())
				val correlation = CommandCorrelationMap.CommandAndTick(id, tickIndex, author, reason)
				collected += RoutedDecision(decision, correlation, callOf(decision))
			}
		}
		return true
	}

	/**
	 * Collects [commands] for the cycle in progress, by [author] for [reason] (Issue #1588): the V2 tools' path.
	 * A [HighLevelCommand.NoOp] is not an action and is not collected. Like [postAll], accepted until the run has
	 * ended, then refused (`false`), counted and logged.
	 */
	fun postCommands(
		commands: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String = ""
	): Boolean {
		val actions = commands.filterNot { it is HighLevelCommand.NoOp }
		if (actions.isEmpty()) return true
		val tickIndex = tickIndexSource()
		synchronized(lock) {
			if (endedRun.ended) {
				endedRun.refuse(actions.size, author)
				return false
			}
			for (command in actions) {
				val id = CommandId(commandIds.incrementAndGet())
				collected += RoutedDecision(command, CommandCorrelationMap.CommandAndTick(id, tickIndex, author, reason))
			}
		}
		return true
	}

	/**
	 * The run's one command-id counter: the ids of every routed command (a driver-thread mint) and of the outcome
	 * line an emergency cancel mints at the drain ([RoutingRun.nextId] to here) number from one source, so no id
	 * repeats inside the outcome channel (Issue #1728 review). The [AtomicLong] makes the cross-thread mints safe.
	 */
	fun nextId(): CommandId = CommandId(commandIds.incrementAndGet())

	/**
	 * Dispatcher thread, before the planner runs (Issue #1639 review): the cycle in progress observed tick
	 * [observedTick] (O), the tick it later hands over with ([handOverCycle]).
	 */
	fun beginCycle(observedTick: Long) {
		synchronized(lock) { cycleObservedTick = observedTick }
	}

	/**
	 * The cycle of an emergency a V2 tool posts during the cycle in progress (Issue #1639 review; ADR part 1 §4): the
	 * cycle's id, reserved by its first emergency post ([claimCycleId]), and the cycle's O as both O and N, because a
	 * tool post belongs to the cycle that observed O. `null` when no cycle is in progress ([beginCycle] not called).
	 */
	fun claimEmergencyCycle(): EmergencyCycle? =
		synchronized(lock) {
			val observed = cycleObservedTick ?: return null
			EmergencyCycle(claimCycleId(), observed, observed)
		}

	/**
	 * The id of the cycle in progress, reserved on the first call of the cycle (Issue #1639 review): the batch
	 * [handOverCycle] hands over carries it, so an emergency of the cycle and its routed commands share one id.
	 */
	fun claimCycleId(): Long =
		synchronized(lock) {
			reservedCycleId ?: cycleIds.incrementAndGet().also { reservedCycleId = it }
		}

	/**
	 * Hands the cycle over: the collected decisions, then [decisions] (the cycle's returned batch, by [author] for
	 * [reason]), observed at [observedTick]. Returns the batch, or `null` when the cycle has no action or the run
	 * has ended (the post is then refused, counted and logged).
	 */
	fun handOverCycle(
		observedTick: Long,
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String
	): HighLevelCycleBatch? {
		val posted = postAll(decisions, author, reason)
		return synchronized(lock) {
			// Issue #1639 review: the hand-over ends the cycle; its reserved id is used here or never.
			val reserved = reservedCycleId
			endCycle()
			if (!posted) return@synchronized null
			val entries =
				collected.toList().also { collected.clear() }.filterNot {
					it.command is HighLevelCommand.NoOp
				}
			when {
				entries.isEmpty() -> {
					null
				}

				// Unreachable belt-and-braces: under the lock invariant an ended run's collected is empty (endRun sets
				// ended and clears collected under this lock; postAll and postCommands refuse and count once ended), so
				// non-empty entries implies not ended. The refusal counter counts arrivals after the end, which the two
				// posts' refusals and this hand-over's early return on a refused post handle; the drop of an in-flight
				// cycle here is the discard-cycle contract, never counted.
				endedRun.ended -> {
					null.also { endedRun.refuse(entries.size, author) }
				}

				else -> {
					HighLevelCycleBatch(reserved ?: cycleIds.incrementAndGet(), observedTick, entries).also { inbox.put(it) }
				}
			}
		}
	}

	/** Whether the cycle in progress posted an emergency ([claimEmergencyCycle]); read before its hand-over. */
	fun emergencyClaimed(): Boolean = synchronized(lock) { reservedCycleId != null }

	/** Drops the collected decisions of a cycle that is discarded (the run stopped while it was in flight). */
	fun discardCycle() {
		synchronized(lock) {
			collected.clear()
			endCycle()
		}
	}

	/** Ends the cycle in progress: its O and its reserved id are forgotten. Under [lock]. */
	private fun endCycle() {
		cycleObservedTick = null
		reservedCycleId = null
	}

	/** The number of batches of the current run handed over and not yet taken; a hint only. */
	fun pendingBatches(): Int = synchronized(lock) { inbox.pending() }

	/**
	 * The commands handed over and not yet taken by the routing thread and O of the oldest such batch, as one value
	 * (Issue #1624): published inside the inbox lock, read without any lock. The dispatcher dock's "high n".
	 */
	val published: QueueDepth get() = inbox.published
}

/**
 * The batches of one run of a [RoutingHandOff] ([RoutingHandOff.openRun]): what that run's routing thread takes.
 *
 * It also keeps the run's count of outstanding cycles (Issue #1482, fix round 1, Copilot thread Asm6A): a batch is
 * outstanding from its hand-over ([put]) until the routing thread [settle]s it (posted to the low-level queue,
 * found empty, or refused), so a batch the routing thread has taken and not yet posted is still counted. [undrained]
 * reads that count together with the queued batches under the same lock as [settle] posts, so a batch moving from
 * the routing thread to the queue is counted exactly once.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutingInbox internal constructor() {
	private val batches = ArrayDeque<HighLevelCycleBatch>()
	private val lock = ReentrantLock()
	private val handedOver = lock.newCondition()
	private var outstanding = 0
	private var waiting = 0
	private val publishedDepth = AtomicReference(QueueDepth.EMPTY)

	/**
	 * The commands of the batches not yet taken and O of the oldest of them, as one value (Issue #1624, ruling D5):
	 * published inside [lock] by every [put] and [take], read without it.
	 */
	internal val published: QueueDepth get() = publishedDepth.get()

	/**
	 * The highest cycle id whose routing is over: its batch posted (or found empty), or its refusals published
	 * (Issue #1833). Routing thread writes, the simulation thread reads it before its drain.
	 */
	@Volatile
	internal var settledCycleId: Long = 0L
		private set

	/** Routing thread: the routing of cycle [cycleId] is over. */
	internal fun publishSettled(cycleId: Long) {
		settledCycleId = maxOf(settledCycleId, cycleId)
	}

	/** Dispatcher thread: hands [batch] over; it is outstanding until settled. */
	internal fun put(batch: HighLevelCycleBatch) {
		lock.withLock {
			outstanding++
			batches.addLast(batch)
			waiting += batch.entries.size
			publishLocked()
			handedOver.signalAll()
		}
	}

	/**
	 * Routing thread only: the next batch, waiting until one arrives (interruptibly: [RoutingThread.close] interrupts
	 * it). The dequeue and the publication of the depth left behind share one critical section with [put] (review
	 * thread 6), so a hand-over racing a take never publishes a count that still holds the taken batch.
	 */
	fun take(): HighLevelCycleBatch =
		lock.withLock {
			while (batches.isEmpty()) handedOver.await()
			val batch = batches.removeFirst()
			waiting -= batch.entries.size
			publishLocked()
			batch
		}

	/** Publishes the depth as one value; the caller holds [lock]. */
	private fun publishLocked() {
		publishedDepth.set(QueueDepth.of(waiting, batches.firstOrNull()?.observedTick ?: QueueDepth.NONE))
	}

	/** The batches handed over and not yet taken. */
	internal fun pending(): Int = lock.withLock { batches.size }

	/** Whether no batch is waiting to be taken. */
	internal fun isEmpty(): Boolean = lock.withLock { batches.isEmpty() }

	/**
	 * Routing thread: [post]s the batch it took (or does nothing for one it does not post) and marks it settled,
	 * both under one lock with [undrained].
	 */
	internal fun settle(post: () -> Unit = {}) {
		lock.withLock {
			post()
			outstanding--
		}
	}

	/**
	 * The cycles of the run not drained: the outstanding batches (handed over, taken or not, and not settled) plus
	 * [queuedBatches], the batches posted and not drained, read under the lock [settle] posts under.
	 */
	internal fun undrained(queuedBatches: () -> Int): Int = lock.withLock { outstanding + queuedBatches() }
}
