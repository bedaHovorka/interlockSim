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
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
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

	/** The queued train was admitted; an approval that admitted nobody is [Refused] (Issue #1923). */
	data object Admitted : CommitResult

	/** A route request reached the kernel: [result] is its answer, granted or refused. */
	data class RouteRequested(
		val result: RouteRequestResult
	) : CommitResult

	/** A release reached the kernel: [release] is its answer, refused (`RouteRelease.refused`) or not. */
	data class RouteReleased(
		val release: RouteRelease
	) : CommitResult

	/** The train-lifecycle port installed the hold (Issue #1483); a refused hold is [Refused]. */
	data object Held : CommitResult

	/**
	 * An emergency cancel of an entered route (case E3, Issue #1484): [signal], the next signal ahead of the train,
	 * is at STOP and latched; the release half was refused with [releaseDenial] (`RELEASE_REFUSED`).
	 */
	data class EmergencyStopped(
		val signal: String,
		val releaseDenial: Denial
	) : CommitResult

	/** A hold for an arm that has no train-lifecycle port: nothing happened. */
	data object NoTrainLifecyclePort : CommitResult

	/** The command was refused at commit with [denial]; nothing changed. */
	data class Refused(
		val denial: Denial
	) : CommitResult

	/**
	 * The command was not carried out and the executor was never called for it: a command it waits on at
	 * the same drain ([LowLevelCommand.SetRoute.afterReleaseOf], a reroute's replacement) did not complete.
	 * [denial] names what it waited on; the waited-on command's own commit keeps its own result beside it.
	 */
	data class NotCarried(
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
 * @property emergencyPostedTick P, the post tick the emergency queue stamped (Issue #1484); `null` for a command of
 *   the main queue. D − P ≤ 1 holds for every emergency command.
 * @since Issue #1480 (Goal 9B SP5.7)
 */
data class CommandCommit(
	val cycleId: Long,
	val observedTick: Long,
	val snapshotTick: Long,
	val drainTick: Long,
	val command: LowLevelCommand,
	val result: CommitResult,
	val emergencyPostedTick: Long? = null
) {
	/** Whether this command came through the emergency channel (Issue #1484). */
	val isEmergency: Boolean get() = emergencyPostedTick != null
}

/**
 * The control-step drain of the [LowLevelCommandQueue] (command-model ADR part 1 §2, "Commit"): the one
 * commit point of a run. Called on the simulation thread inside `ControlStepListener.onControlStep`.
 *
 * - **Emergency first** (Issue #1484): with an [EmergencyChannel] the emergency queue is drained first, at every
 *   drain, whatever the main queue holds; its commits carry the post tick P.
 * - It takes every queued batch whole ([LowLevelCommandQueue.drain]), so a batch is never split across
 *   drains, and carries out its commands in order: a command sees live state after the earlier commands
 *   of the same drain (P4). There is no batch atomicity and no retry.
 * - A batch whose D − N exceeds [stalenessBound] (K) is refused whole: one `STALE_SNAPSHOT` denial
 *   ([Denial.Stale], class REPLAN, stage COMMIT) per command, nothing carried out. An inline arm never
 *   meets it, because its O = N = D.
 * - A `SetRoute` that is the replacement of a `reroute` ([LowLevelCommand.SetRoute.afterReleaseOf]) is
 *   carried out only when the release of that route, at this same drain, went through (granted, or deferred
 *   in the approach lock, Issue #1639): refused, the replacement is recorded `NOT CARRIED` with its own typed
 *   denial naming the cancellation, and
 *   [LowLevelCommandExecutor] is never called for it (ADR part 2 §2.3, the reroute row: the cancel half
 *   is the precondition of the set half).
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
	private val stalenessBound: Int = STALENESS_BOUND_STEPS,
	private val emergency: EmergencyChannel? = null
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
		drainEmergency(drainTick, commits, onCommit)
		for (batch in queue.drain()) {
			val stale = drainTick - batch.snapshotTick > stalenessBound
			for (command in batch.commands) {
				val result =
					if (stale) {
						CommitResult.Refused(staleDenial(batch.snapshotTick, drainTick, stalenessBound))
					} else {
						heldReplacement(command, batch.snapshotTick, drainTick, commits)
							?: brokenChain(command, batch.snapshotTick, drainTick, commits)
							?: executor.execute(command, batch.snapshotTick, drainTick)
					}
				val commit =
					CommandCommit(batch.cycleId, batch.observedTick, batch.snapshotTick, drainTick, command, result)
				commits += commit
				onCommit(commit)
			}
		}
		return commits
	}

	/**
	 * The emergency queue first, at every drain, whatever the main queue holds (Issue #1484; the #1450 ruling): each
	 * post is carried out by the channel's executor and never refused stale (the channel is exempt from
	 * `STALE_SNAPSHOT`, ADR part 2 §2.6). A post with no cycle has O = N = P.
	 */
	private fun drainEmergency(
		drainTick: Long,
		commits: MutableList<CommandCommit>,
		onCommit: (CommandCommit) -> Unit
	) {
		val channel = emergency ?: return
		for (post in channel.queue.drain()) {
			val result = channel.executor.executeEmergency(post.command, drainTick)
			val cycle = post.cycle
			val commit =
				CommandCommit(
					cycleId = cycle?.cycleId ?: EmergencyCycle.SYSTEM_CYCLE_ID,
					observedTick = cycle?.observedTick ?: post.postedTick,
					snapshotTick = cycle?.snapshotTick ?: post.postedTick,
					drainTick = drainTick,
					command = post.command,
					result = result,
					emergencyPostedTick = post.postedTick
				)
			commits += commit
			onCommit(commit)
		}
	}

	/**
	 * The `NOT CARRIED` result for a `SetRoute` that is a reroute's replacement
	 * ([LowLevelCommand.SetRoute.afterReleaseOf]) whose cancellation did not go through at this drain; the
	 * executor is never called for it. `null` when the command waits on nothing or its wait is over: the
	 * immediately preceding command of the batch is the release of that route and the release was not refused.
	 * A release deferred in the approach lock counts as gone through (Issue #1639): the start signal is at STOP,
	 * and the kernel refuses the replacement if it needs a section the lock still holds.
	 */
	private fun heldReplacement(
		command: LowLevelCommand,
		snapshotTick: Long,
		drainTick: Long,
		commits: List<CommandCommit>
	): CommitResult.NotCarried? {
		val setRoute = command as? LowLevelCommand.SetRoute ?: return null
		val routeId = setRoute.afterReleaseOf ?: return null
		val previous = commits.lastOrNull()
		val priorReleaseRouteId = (previous?.command as? LowLevelCommand.ReleaseRoute)?.routeId
		val cause =
			when {
				priorReleaseRouteId != routeId -> {
					"no completed cancellation of $routeId preceded it at this drain"
				}

				else -> {
					when (val priorResult = previous.result) {
						is CommitResult.Refused -> {
							"the cancellation of $routeId was refused: ${priorResult.denial.code.name}"
						}

						is CommitResult.RouteReleased -> {
							when {
								priorResult.release.refused != null -> {
									"the cancellation of $routeId was refused: ${priorResult.release.refused.code.name}"
								}

								// A deferral (the approach lock, *přibližovací závěr*) put the start signal to STOP
								// and keeps the locked sections reserved: the replacement goes to the kernel, which
								// grants it only if it needs none of them (RouteRecheck.replacesRouteId; the
								// traffic-simulation-expert ruling, round 2, 2026-12-12, Issue #1639).
								else -> {
									return null
								}
							}
						}

						else -> {
							"the cancellation of $routeId did not complete at this drain"
						}
					}
				}
			}
		return notCarried(routeId, snapshotTick, drainTick, cause)
	}

	/**
	 * The `NOT CARRIED` result for a later route of a multi-route `set_route` chain
	 * ([LowLevelCommand.SetRoute.afterSetRouteOf], Issue #1639) whose route before it was not granted at this drain:
	 * the chain commits in travel order, and at the first route refused the later ones are not carried out; the
	 * earlier granted routes are kept and the train stops at the signal where the chain broke
	 * (traffic-simulation-expert ruling 2026-12-12). `null` when the command is no chain link or its link held.
	 */
	private fun brokenChain(
		command: LowLevelCommand,
		snapshotTick: Long,
		drainTick: Long,
		commits: List<CommandCommit>
	): CommitResult.NotCarried? {
		val setRoute = command as? LowLevelCommand.SetRoute ?: return null
		val before = setRoute.afterSetRouteOf ?: return null
		val previous = commits.lastOrNull()
		val previousRoute = previous?.command as? LowLevelCommand.SetRoute
		val granted =
			previousRoute?.routeKey == before &&
				(previous.result as? CommitResult.RouteRequested)?.result is RouteRequestResult.Reserved
		if (granted) return null
		return CommitResult.NotCarried(
			Denial.PreconditionChanged(
				code = DenialCode.PRECONDITION_CHANGED,
				detail = "not set: the route before it, to ${previousRoute?.toName ?: setRoute.fromName}, was not set",
				conflictAt = ConflictElement(ConflictKind.ROUTE, setRoute.routeKey),
				n = snapshotTick,
				d = drainTick
			)
		)
	}

	/**
	 * The typed denial of a replacement that was not carried out, naming what its cancellation came to
	 * ([cause]) on top of its own result; the cancellation's refusal stays visible as that command's own
	 * commit, so both outcomes reach the agent (a deferred cancellation goes through and never lands here).
	 * The class is REPLAN at COMMIT: the set half is re-requested once the cancellation has gone through.
	 *
	 * The detail names no train: it reaches only a V2 `reroute` line, headed by the call that already names
	 * it (ADR part 2 §2.3, amendment 1 of 2026-12-14; KTL review B5).
	 */
	private fun notCarried(
		routeId: String,
		snapshotTick: Long,
		drainTick: Long,
		cause: String
	): CommitResult.NotCarried =
		CommitResult.NotCarried(
			Denial.PreconditionChanged(
				code = DenialCode.PRECONDITION_CHANGED,
				detail = "replacement not carried out: $cause",
				conflictAt = ConflictElement(ConflictKind.ROUTE, routeId),
				n = snapshotTick,
				d = drainTick
			)
		)

	companion object {
		/** K, the staleness bound in control steps (ADR part 1 §3.1): D − N > K is refused. */
		const val STALENESS_BOUND_STEPS: Int = 2

		/**
		 * The `STALE_SNAPSHOT` denial of a command translated at [snapshotTick] (N) and drained at [drainTick] (D),
		 * D − N above [stalenessBound]; also the refusal of a SEMI_AUTO row of an inline arm (Issue #1619).
		 */
		fun staleDenial(
			snapshotTick: Long,
			drainTick: Long,
			stalenessBound: Int = STALENESS_BOUND_STEPS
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
	}
}
