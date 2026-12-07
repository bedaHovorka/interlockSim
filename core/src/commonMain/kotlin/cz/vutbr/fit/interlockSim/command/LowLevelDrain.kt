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

import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * Carries out one low-level command against live state on the simulation thread, at drain [drainTick]
 * (command-model ADR part 1 §2, "Commit"). [NetworkCommandExecutor] is the ports-backed one.
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
fun interface LowLevelCommandExecutor {
	/**
	 * Carries out [command], translated against the snapshot of tick [snapshotTick] (N), at drain
	 * [drainTick] (D), and says what came of it.
	 */
	fun execute(
		command: LowLevelCommand,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult
}

/**
 * What carrying out one low-level command at the drain gave.
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
sealed interface CommitResult {
	/** Carried out; the command has no result of its own. */
	data object Done : CommitResult

	/** The queued train was admitted. */
	data object Admitted : CommitResult

	/** A route request reached the kernel: [result] is its answer, granted or refused. */
	data class RouteRequested(
		val result: RouteRequestResult
	) : CommitResult

	/** A release reached the kernel: [release] is its answer, refused (`RouteRelease.refused`) or not. */
	data class RouteReleased(
		val release: RouteRelease
	) : CommitResult

	/** A hold reached the train-lifecycle port; [accepted] is its answer. */
	data class HoldRequested(
		val accepted: Boolean
	) : CommitResult

	/** A hold for an arm that has no train-lifecycle port: nothing happened (today's behaviour). */
	data object NoTrainLifecyclePort : CommitResult

	/** The command was refused at commit with [denial]; nothing changed. */
	data class Refused(
		val denial: Denial
	) : CommitResult
}

/**
 * One low-level command at its drain: the stamps of ADR part 1 §2 and what came of it.
 *
 * @property cycleId the cycle of the command's batch
 * @property observedTick O, the tick the cycle observed
 * @property snapshotTick N, the tick of the snapshot the translator read
 * @property drainTick D, the tick of the drain that took the batch
 * @property command the command
 * @property result what came of it
 * @since Issue #1480 (Goal 9B SP5.7)
 */
data class CommandCommit(
	val cycleId: Long,
	val observedTick: Long,
	val snapshotTick: Long,
	val drainTick: Long,
	val command: LowLevelCommand,
	val result: CommitResult
)

/**
 * The control-step drain of the [LowLevelCommandQueue] (command-model ADR part 1 §2, "Commit"): the one
 * commit point of a run. Called on the simulation thread inside `ControlStepListener.onControlStep`.
 *
 * - It takes every queued batch whole ([LowLevelCommandQueue.drain]), so a batch is never split across
 *   drains, and carries out its commands in order: a command sees live state after the earlier commands
 *   of the same drain (P4). There is no batch atomicity and no retry.
 * - A batch whose D − N exceeds [stalenessBound] (K) is refused whole: one `STALE_SNAPSHOT` denial
 *   ([Denial.Stale], class REPLAN, stage COMMIT) per command, nothing carried out. An inline arm never
 *   meets it, because its O = N = D.
 * - Every other command goes to [executor], whose port calls re-check it against live state (#1465).
 * - [drainAt]'s `onCommit` sees each command right after it is carried out, before the next one, so an arm
 *   keeps its per-command bookkeeping in the order it had before the translator.
 *
 * An exception of [executor] is not caught here: an arm that isolates bad arguments catches around its call.
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
class LowLevelDrain(
	private val queue: LowLevelCommandQueue,
	private val executor: LowLevelCommandExecutor,
	private val stalenessBound: Int = STALENESS_BOUND_STEPS
) {
	/**
	 * Drains the queue at drain tick [drainTick] (D), carries out or refuses each command, and returns the
	 * commits in drain order.
	 */
	fun drainAt(
		drainTick: Long,
		onCommit: (CommandCommit) -> Unit = {}
	): List<CommandCommit> {
		val commits = mutableListOf<CommandCommit>()
		for (batch in queue.drain()) {
			val stale = drainTick - batch.snapshotTick > stalenessBound
			for (command in batch.commands) {
				val result =
					if (stale) {
						CommitResult.Refused(staleDenial(batch.snapshotTick, drainTick))
					} else {
						executor.execute(command, batch.snapshotTick, drainTick)
					}
				val commit =
					CommandCommit(batch.cycleId, batch.observedTick, batch.snapshotTick, drainTick, command, result)
				commits += commit
				onCommit(commit)
			}
		}
		return commits
	}

	private fun staleDenial(
		snapshotTick: Long,
		drainTick: Long
	): Denial.Stale =
		Denial.Stale(
			code = DenialCode.STALE_SNAPSHOT,
			detail =
				"Planned on the snapshot of tick $snapshotTick, drained at tick $drainTick: older than " +
					"$stalenessBound control steps",
			n = snapshotTick,
			d = drainTick,
			k = stalenessBound
		)

	companion object {
		/** K, the staleness bound in control steps (ADR part 1 §3.1): D − N > K is refused. */
		const val STALENESS_BOUND_STEPS: Int = 2
	}
}
