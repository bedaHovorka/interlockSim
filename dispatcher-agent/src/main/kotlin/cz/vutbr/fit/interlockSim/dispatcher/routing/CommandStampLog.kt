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

import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand

/**
 * The record of one routed low-level command at its drain (command-model ADR part 1 §1, R8 as amended): seq,
 * cycle id, O, N and D, all stamped on the simulation thread.
 *
 * @property seq the run-wide sequence number, assigned at the drain in drain order, from 0
 * @property cycleId the [HighLevelCycleBatch.cycleId] of the command's batch
 * @property observedTick O, the tick the dispatcher cycle observed
 * @property snapshotTick N, the tick of the snapshot the routing thread translated against
 * @property drainTick D, the tick of the drain that took the command
 * @property command the command
 * @property result what came of it; a `STALE_SNAPSHOT` refusal when D − N exceeded K
 * @property parent the high-level command [command] was translated from (Issue #1482): what a replay translates
 *   again at D against snapshot N; `null` only for a command whose parent decision has no command form, or for a
 *   command of the emergency channel with no routed parent
 * @property emergencyPostedTick P of a command of the emergency channel (Issue #1484); `null` for every other
 * @since Issue #1481 (Goal 9B SP5.8)
 */
data class CommandStamp(
	val seq: Long,
	val cycleId: Long,
	val observedTick: Long,
	val snapshotTick: Long,
	val drainTick: Long,
	val command: LowLevelCommand,
	val result: CommitResult,
	val parent: HighLevelCommand? = null,
	val emergencyPostedTick: Long? = null
)

/**
 * The per-command stamps of a run, kept in memory (Issue #1481). The simulation thread appends at the drain;
 * any thread may read [stamps]. #1482 writes them, and the D − N and D − O distributions, to the run JSON.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class CommandStampLog {
	private val lock = Any()
	private val recorded = mutableListOf<CommandStamp>()
	private val translationRefusedCycles = linkedSetOf<Long>()

	/** Simulation thread: stamps [commit], translated from [parent], with the next seq and keeps it. */
	fun record(
		commit: CommandCommit,
		parent: HighLevelCommand? = null
	): CommandStamp =
		synchronized(lock) {
			val stamp =
				CommandStamp(
					seq = recorded.size.toLong(),
					cycleId = commit.cycleId,
					observedTick = commit.observedTick,
					snapshotTick = commit.snapshotTick,
					drainTick = commit.drainTick,
					command = commit.command,
					result = commit.result,
					parent = parent,
					emergencyPostedTick = commit.emergencyPostedTick
				)
			recorded += stamp
			stamp
		}

	/** A copy of every stamp so far, in seq order. */
	fun stamps(): List<CommandStamp> = synchronized(lock) { recorded.toList() }

	/**
	 * Simulation thread, at the drain that reports it: a decision of cycle [cycleId] was refused at translation
	 * (Issue #1572), so the cycle counters count that cycle even when nothing of it was drained.
	 */
	fun noteRefusedAtTranslation(cycleId: Long) {
		synchronized(lock) { translationRefusedCycles += cycleId }
	}

	/** The cycles with a decision refused at translation so far, in the order they were noted. */
	fun refusedAtTranslation(): Set<Long> = synchronized(lock) { translationRefusedCycles.toSet() }
}
