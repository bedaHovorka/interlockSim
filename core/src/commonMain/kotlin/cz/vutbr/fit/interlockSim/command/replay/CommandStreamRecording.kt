/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.replay

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * One drained low-level command of a recorded command stream (Issue #1482; command-model ADR part 1 §6): seq,
 * cycle id, O, N, D, author, the high-level command it was translated from and the low-level command itself,
 * with what came of it at D. All ticks were stamped on the simulation thread.
 *
 * @property seq the run-wide sequence number, assigned at the drain in drain order
 * @property cycleId the cycle of the command's batch
 * @property observedTick O, the tick the cycle observed
 * @property snapshotTick N, the tick of the snapshot the translator read
 * @property drainTick D, the tick of the drain that took the command
 * @property author the author of the command; `null` for an unattributed one (#1477)
 * @property parentSeq the position of [parent] in its cycle's high-level batch
 * @property parent the high-level command the replay translates again at D against snapshot N
 * @property command the low-level command the translator gave; a stale batch is replayed from it, with no snapshot
 * @property result what came of it: the denial code of a refusal ([RailwayEventLog.refusalCode]), else the result word
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class RecordedCommand(
	val seq: Long,
	val cycleId: Long,
	val observedTick: Long,
	val snapshotTick: Long,
	val drainTick: Long,
	val author: ActionAuthor?,
	val parentSeq: Long,
	val parent: HighLevelCommand,
	val command: LowLevelCommand,
	val result: String
) {
	/** D − N, in control steps. */
	val drainLagFromSnapshot: Long get() = drainTick - snapshotTick

	/** D − O, in control steps. */
	val drainLagFromObservation: Long get() = drainTick - observedTick

	companion object {
		/** The record of [commit], drained as number [seq], translated from [parent]. */
		fun of(
			seq: Long,
			commit: CommandCommit,
			parent: HighLevelCommand
		): RecordedCommand =
			RecordedCommand(
				seq = seq,
				cycleId = commit.cycleId,
				observedTick = commit.observedTick,
				snapshotTick = commit.snapshotTick,
				drainTick = commit.drainTick,
				author = commit.command.author,
				parentSeq = commit.command.parentSeq,
				parent = parent,
				command = commit.command,
				result = RailwayEventLog.refusalCode(commit.result) ?: RailwayEventLog.successOf(commit.result)
			)
	}
}

/**
 * A recorded command stream (Issue #1482): what a replay needs to re-simulate a run with no dispatcher thread,
 * and the outcome it must reproduce.
 *
 * @property header what the running build must share with the recording ([ReplayHeader.firstMismatch])
 * @property requestedEndTime the end time the run was started with, in simulated seconds
 * @property trains the process-wide names of the run's trains in generation order: the replay maps the recorded
 *   commands' train names to its own trains by this order
 * @property commands the drained commands, in seq order
 * @property outcome the railway outcome of the recorded run
 * @property dispatcherModeAlwaysAuto whether the dispatcher mode stayed AUTO for the whole run (Issue #1482, fix round
 *   2): a replay runs in AUTO with no approver, so a run in which an operator switched to MANUAL or SEMI_AUTO cannot
 *   be replayed; `null` when the recording does not say. A run with no dispatcher mode (the scripted runs) is AUTO.
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class CommandStreamRecording(
	val header: ReplayHeader,
	val requestedEndTime: Double,
	val trains: List<String>,
	val commands: List<RecordedCommand>,
	val outcome: ReplayOutcome,
	val dispatcherModeAlwaysAuto: Boolean? = true
)

/**
 * Collects the drained commands of a run in drain order (Issue #1482), on the simulation thread.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class CommandStreamRecorder {
	private val recorded = mutableListOf<RecordedCommand>()

	/** Records [commit], translated from [parent], with the next seq. */
	fun record(
		commit: CommandCommit,
		parent: HighLevelCommand
	): RecordedCommand = RecordedCommand.of(recorded.size.toLong(), commit, parent).also { recorded += it }

	/** The commands so far, in seq order. */
	fun commands(): List<RecordedCommand> = recorded.toList()
}

/**
 * The per-run figures of a command stream (ADR part 1 §3.2, requirement 4; key spellings of #1476): the D − N
 * and D − O distributions (control steps to count, ascending) and the cycle counters. Undrained commands have no
 * D and are in neither distribution; they are counted only as undrained cycles.
 *
 * @property drainLagDn the D − N distribution
 * @property drainLagDo the D − O distribution
 * @property cyclesPartial cycles with at least one command carried out (a mode gate drop `NotCarried` and a
 *   run with no train lifecycle port `NoTrainLifecyclePort` are neither) and one refused at commit or a decision
 *   refused at translation (Issue #1572), not stale
 * @property cyclesRefused cycles whose every command was refused, a cycle refused whole at translation included (Issue
 *   #1572). A cycle whose decision was refused at translation can still have accepted commands queued at the run's
 *   end: then it counts here and as an undrained cycle; both figures are diagnostic and stay out of the compared
 *   railway outcome
 * @property cyclesStale cycles refused whole as `STALE_SNAPSHOT`
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class CommandStreamFigures(
	val drainLagDn: Map<Long, Long>,
	val drainLagDo: Map<Long, Long>,
	val cyclesPartial: Long,
	val cyclesRefused: Long,
	val cyclesStale: Long
) {
	companion object {
		private const val STALE = "STALE_SNAPSHOT"

		/** The figures of [commands], with the cycles that had a decision refused at translation ([refusedAtTranslation]). */
		fun of(
			commands: List<RecordedCommand>,
			refusedAtTranslation: Set<Long> = emptySet()
		): CommandStreamFigures {
			val drained = commands.groupBy { it.cycleId }
			val stale = drained.values.count { cycle -> cycle.all { it.result == STALE } }
			// Issue #1572 (R37 Q4): a refusal at translation counts like a refusal of the cycle; a cycle refused whole
			// at translation has no drained command and is a refused cycle. A cycle partially refused at translation
			// (its other commands accepted and possibly queued) can stay counted in a run's undrained cycles besides
			// this figure; both are diagnostic only.
			val refusedWhole = (refusedAtTranslation - drained.keys).size
			val refused =
				drained.values.count { cycle -> cycle.none { it.result == STALE } && cycle.all { it.isRefusal() } }
			// Issue #1572 review: partial requires a command CARRIED OUT - a mode gate drop (`NotCarried`) and
			// a run with no train lifecycle port (`NoTrainLifecyclePort`) are skips, not carried-out commands.
			val partial =
				drained.count { (cycleId, cycle) ->
					cycle.any { it.result in CARRIED_OUT_RESULTS } &&
						(cycleId in refusedAtTranslation || cycle.any { it.isRefusal() && it.result != STALE })
				}
			return CommandStreamFigures(
				drainLagDn = histogram(commands.map { it.drainLagFromSnapshot }),
				drainLagDo = histogram(commands.map { it.drainLagFromObservation }),
				cyclesPartial = partial.toLong(),
				cyclesRefused = (refused + refusedWhole).toLong(),
				cyclesStale = stale.toLong()
			)
		}

		private fun histogram(values: List<Long>): Map<Long, Long> =
			values
				.groupingBy { it }
				.eachCount()
				.entries
				.sortedBy { it.key }
				.associate { it.key to it.value.toLong() }

		private fun RecordedCommand.isRefusal(): Boolean = result in REFUSAL_CODES

		/** Every result word that means the command was carried out (the success words of [RailwayEventLog]). */
		private val CARRIED_OUT_RESULTS: Set<String> =
			setOf("Admitted", "Done", "Held", "NOTHING_RELEASED", "RELEASED", "Reserved")

		/** Every denial code name: a [RecordedCommand.result] in it is a refusal. */
		private val REFUSAL_CODES: Set<String> =
			DenialCode.entries
				.map { it.name }
				.toSet()
	}
}
