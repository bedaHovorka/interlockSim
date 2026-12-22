/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The dispatcher cycle an emergency command comes from (command-model ADR part 1 §4): its id, the tick O it observed
 * and the tick N of the snapshot its tool or translator read. D − N > 1 counts as an R9 latency breach.
 *
 * The id is the cycle's own (Issue #1484 convention): the inline pipeline's cycle id, or for a V2 tool post the id of
 * the batch its cycle hands over, so the cycle counters group the emergency with its cycle. For a V2 tool post N is
 * the cycle's tick, like O (ADR part 1 §4; Issue #1639 review): the tool runs inside the cycle that observed O.
 *
 * @since Issue #1484 (Goal 9B SP5.11)
 */
data class EmergencyCycle(
	val cycleId: Long,
	val observedTick: Long,
	val snapshotTick: Long
) {
	companion object {
		/**
		 * The cycle id of a post with no dispatcher cycle (`EMERGENCY_SYSTEM`): its O and N are its post tick P.
		 * The cycle counters of the command stream leave it out.
		 */
		const val SYSTEM_CYCLE_ID: Long = -1L
	}
}

/**
 * One command in the emergency queue: the command, its cycle (`null` for a post with no dispatcher cycle) and the
 * post tick P the queue stamped under its lock.
 *
 * @since Issue #1484 (Goal 9B SP5.11)
 */
data class EmergencyPost(
	val command: LowLevelCommand,
	val cycle: EmergencyCycle?,
	val postedTick: Long
)

/**
 * The emergency queue of the R9 channel (command-model ADR part 1 §4 and part 2 §2.6; the #1450 ruling): restricting
 * commands posted as soon as their tool or translator runs, outside the routing batch, and drained first at every
 * control-step drain ([LowLevelDrain]), on the simulation thread. Nothing here reaches the simulation engine: no
 * `Process.reactivate` and no scheduled event from another thread.
 *
 * - **The post tick P.** [post] reads the published tick ([tickSource], the loop's `latestObservation.tick`) inside
 *   the same lock the drain takes, so a post ordered before drain t has P ∈ {t − 1, t}: D − P ≤ 1 holds exactly.
 * - **Writers.** [post] is the only public writer and takes only a [LowLevelCommand.Restricting] command. A
 *   recorded command that a replay puts back goes through [replayPost], which also takes the other commands, so the
 *   channel can refuse them at commit (`DROPPED_INVALID`); only a replay reaches it
 *   ([cz.vutbr.fit.interlockSim.command.replay.CommandStreamReplayer.repostEmergency]).
 * - **Accepted posts.** The queue counts the posts it accepted per author ([acceptedPostsBy]): a dispatcher cycle
 *   takes a mark at its start, so a timed-out cycle that already posted an emergency command can be told apart (the
 *   traffic-simulation-expert ruling on `TIMEOUT_WITH_EMERGENCY`). A replayed command is not counted.
 *
 * The lock is `kotlinx.atomicfu.locks.SynchronizedObject`, the idiom of [LowLevelCommandQueue] (Issue #1478),
 * measured to pass the commonMain purity gate on JVM and linuxX64.
 *
 * @param tickSource the tick of the latest published observation; read under the lock only
 * @since Issue #1484 (Goal 9B SP5.11)
 */
class EmergencyCommandQueue(
	private val tickSource: () -> Long
) {
	private val lock = SynchronizedObject()
	private val pending = ArrayDeque<EmergencyPost>()
	private val acceptedByAuthor = mutableMapOf<ActionAuthor?, Long>()
	private val publishedPending = atomic(0)

	/**
	 * The posts not drained yet, published inside the lock by every post and drain and read without it (Issue #1624,
	 * ruling D5): the dispatcher dock's "+E n". A single atomic load; nothing in a run decision reads it.
	 */
	val waitingPosts: Int get() = publishedPending.value

	/**
	 * Posts [command] of [cycle] (`null` for a post with no dispatcher cycle, `EMERGENCY_SYSTEM`) behind every
	 * earlier post, and returns its post tick P, stamped under the lock.
	 */
	fun post(
		command: LowLevelCommand.Restricting,
		cycle: EmergencyCycle? = null
	): Long =
		synchronized(lock) {
			acceptedByAuthor[command.author] = (acceptedByAuthor[command.author] ?: 0L) + 1L
			enqueueLocked(command, cycle)
		}

	/**
	 * A recorded command put back by a replay at its drain (command-model ADR part 1 §6): any command, so that the
	 * channel refuses one that is not restricting, as it would at the run. [postedTick] is the recorded P, kept as it
	 * was so the replayed stream equals the recorded one (a live P is D - 1 or D, which the re-stamped D would
	 * change); `null` stamps the published tick as [post] does.
	 */
	internal fun replayPost(
		command: LowLevelCommand,
		cycle: EmergencyCycle?,
		postedTick: Long? = null
	): Long = synchronized(lock) { enqueueLocked(command, cycle, postedTick) }

	/** Stamps P and enqueues; the caller holds the lock. */
	private fun enqueueLocked(
		command: LowLevelCommand,
		cycle: EmergencyCycle?,
		recordedTick: Long? = null
	): Long {
		val postedTick = recordedTick ?: tickSource()
		pending.addLast(EmergencyPost(command, cycle, postedTick))
		publishedPending.value = pending.size
		return postedTick
	}

	/** Takes every queued post in posting order; an empty list when nothing is queued. Simulation thread. */
	internal fun drain(): List<EmergencyPost> =
		synchronized(lock) {
			if (pending.isEmpty()) {
				emptyList()
			} else {
				pending.toList().also {
					pending.clear()
					publishedPending.value = 0
				}
			}
		}

	/** How many posts of [author] this queue has accepted so far, drained or not; replayed commands not counted. */
	fun acceptedPostsBy(author: ActionAuthor): Long = synchronized(lock) { acceptedByAuthor[author] ?: 0L }

	/** The number of posts not drained yet; a hint only, it may change at once. */
	fun pendingPosts(): Int = synchronized(lock) { pending.size }
}

/**
 * Carries out one command of the emergency channel on the simulation thread at drain [drainTick]: only
 * `EmergencyCancel` and `EmergencyHold`; anything else is refused `DROPPED_INVALID` (ADR part 2 §2.6).
 *
 * @since Issue #1484 (Goal 9B SP5.11)
 */
fun interface EmergencyCommandExecutor {
	/** Carries out [command] from the emergency queue at drain [drainTick] and says what came of it. */
	fun executeEmergency(
		command: LowLevelCommand,
		drainTick: Long
	): CommitResult
}

/**
 * The emergency channel of one arm: its queue and the executor of its commands, drained first by the arm's
 * [LowLevelDrain].
 *
 * @since Issue #1484 (Goal 9B SP5.11)
 */
class EmergencyChannel(
	val queue: EmergencyCommandQueue,
	val executor: EmergencyCommandExecutor
)
