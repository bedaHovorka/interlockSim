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
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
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
 * @property drainTick D, the tick of the drain that took the command; 1 (the first control step) or later
 * @property author the author of the command; `null` for an unattributed one (#1477)
 * @property parentSeq the position of [parent] in its cycle's high-level batch; `null` exactly when [parent] is
 * @property parent the high-level command the replay translates again at D against snapshot N; `null` exactly for a
 *   command of `EMERGENCY_SYSTEM`, which no dispatcher cycle decided (Issue #1484). An LLM emergency command keeps its
 *   `cancel_route(emergency = true)` parent
 * @property command the low-level command the translator gave; a stale batch is replayed from it, with no snapshot
 * @property result what came of it: the denial code of a refusal ([RailwayEventLog.refusalCode]), else the result word
 * @property emergencyPostedTick P, the post tick of a command of the emergency channel (Issue #1484); `null` for a
 *   command of the main queue. A replay puts such a command back on the emergency channel at its D, with no snapshot.
 *   P is D - 1 or D, as the queue stamps it under the drain's lock (Issue #1788)
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class RecordedCommand(
	val seq: Long,
	val cycleId: Long,
	val observedTick: Long,
	val snapshotTick: Long,
	val drainTick: Long,
	val author: ActionAuthor?,
	val parentSeq: Long?,
	val parent: HighLevelCommand?,
	val command: LowLevelCommand,
	val result: String,
	val emergencyPostedTick: Long? = null
) {
	init {
		require((parent == null) == (author == ActionAuthor.EMERGENCY_SYSTEM)) {
			"A recorded command has no parent exactly when EMERGENCY_SYSTEM posted it (author $author, parent $parent)"
		}
		require((parentSeq == null) == (parent == null)) { "parentSeq is null exactly when parent is" }
		require(drainTick >= 1) { "A command is drained at the first control step or later; got drain tick $drainTick" }
		require(emergencyPostedTick == null || emergencyPostedTick in drainTick - 1..drainTick) {
			"An emergency command is posted at its drain tick or the tick before it; " +
				"got post tick $emergencyPostedTick and drain tick $drainTick"
		}
	}

	/** D − N, in control steps. */
	val drainLagFromSnapshot: Long get() = drainTick - snapshotTick

	/** D − O, in control steps. */
	val drainLagFromObservation: Long get() = drainTick - observedTick

	/** The record went through the emergency channel: posted by `EMERGENCY_SYSTEM`, or replayed from the queue. */
	val isEmergency: Boolean get() = emergencyPostedTick != null

	/** The train [command] names, or `null` for one that names a route or a switch (Issue #1622). */
	val trainName: String? get() = command.trainName()

	/**
	 * Whether this command is an R9 latency breach (Issue #1484; ADR part 1 §4): a command of the emergency channel of
	 * a dispatcher cycle with D − N > 1. A command of `EMERGENCY_SYSTEM` belongs to no cycle and is never one. The one
	 * definition, shared by [CommandStreamFigures.emergencyLatencyBreaches] and the GUI's breach entries (Issue #1622).
	 */
	val isEmergencyLatencyBreach: Boolean
		get() = emergencyPostedTick != null && cycleId != EmergencyCycle.SYSTEM_CYCLE_ID && drainLagFromSnapshot > 1

	companion object {
		/**
		 * The record of [commit], drained as number [seq], translated from [parent]. A command of `EMERGENCY_SYSTEM`
		 * is recorded with no parent, whatever [parent] says.
		 */
		fun of(
			seq: Long,
			commit: CommandCommit,
			parent: HighLevelCommand?
		): RecordedCommand {
			val system = commit.command.author == ActionAuthor.EMERGENCY_SYSTEM
			return RecordedCommand(
				seq = seq,
				cycleId = commit.cycleId,
				observedTick = commit.observedTick,
				snapshotTick = commit.snapshotTick,
				drainTick = commit.drainTick,
				author = commit.command.author,
				parentSeq = if (system) null else commit.command.parentSeq,
				parent = if (system) null else parent,
				command = commit.command,
				result = RailwayEventLog.refusalCode(commit.result) ?: RailwayEventLog.successOf(commit.result),
				emergencyPostedTick = commit.emergencyPostedTick
			)
		}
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
) {
	/**
	 * The simulated time of [command]'s drain: D × the header's control step (Issue #1622). The GUI shows it as the
	 * time of an R9 breach entry; the breach itself is defined in ticks.
	 */
	fun drainSimTime(command: RecordedCommand): Double = command.drainTick * header.controlStepSimSeconds

	/**
	 * The commands drained after the run's last control step, in seq order (Issue #1788): the one owner of the drain
	 * window a replay can feed. Tick k fires at t = (k - 1) * step (the first control step is at t = 0, and one fires
	 * at t == [requestedEndTime]: end time 20 gives 11 steps, pinned by `ShuntingLoopControlPeriodTest`), so a
	 * command is outside when (D - 1) * step > [requestedEndTime]. A D before the first step cannot be recorded
	 * ([RecordedCommand]).
	 */
	fun commandsOutsideDrainWindow(): List<RecordedCommand> =
		commands.filter { (it.drainTick - 1) * header.controlStepSimSeconds > requestedEndTime }
}

/**
 * Collects the drained commands of a run in drain order (Issue #1482), on the simulation thread.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class CommandStreamRecorder {
	private val recorded = mutableListOf<RecordedCommand>()

	/** Records [commit], translated from [parent] (`null` for an `EMERGENCY_SYSTEM` command), with the next seq. */
	fun record(
		commit: CommandCommit,
		parent: HighLevelCommand?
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
 * @property emergencyLatencyBreaches commands of the emergency channel of a dispatcher cycle with D − N > 1, the R9
 *   latency breaches (Issue #1484); a command of `EMERGENCY_SYSTEM` belongs to no cycle and is in none of the figures
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class CommandStreamFigures(
	val drainLagDn: Map<Long, Long>,
	val drainLagDo: Map<Long, Long>,
	val cyclesPartial: Long,
	val cyclesRefused: Long,
	val cyclesStale: Long,
	val emergencyLatencyBreaches: Long = 0L
) {
	companion object {
		private const val STALE = "STALE_SNAPSHOT"

		/** The figures of [commands], with the cycles that had a decision refused at translation ([refusedAtTranslation]). */
		fun of(
			commands: List<RecordedCommand>,
			refusedAtTranslation: Set<Long> = emptySet()
		): CommandStreamFigures {
			// Issue #1484: a command of EMERGENCY_SYSTEM belongs to no dispatcher cycle.
			val drained = commands.filter { it.cycleId != EmergencyCycle.SYSTEM_CYCLE_ID }.groupBy { it.cycleId }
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
				cyclesStale = stale.toLong(),
				// Issue #1484 (ADR part 1 §4): an emergency command of a dispatcher cycle with D - N > 1.
				emergencyLatencyBreaches = commands.count { it.isEmergencyLatencyBreach }.toLong()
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

/**
 * The high-level parent of a command of the emergency channel that reached the drain with none (Issue #1484): an
 * `EmergencyCancel` of a dispatcher is `cancel_route(route, emergency = true)`; a command of `EMERGENCY_SYSTEM`, and
 * every other command, has none.
 */
fun LowLevelCommand.emergencyParent(): HighLevelCommand? =
	when {
		author == ActionAuthor.EMERGENCY_SYSTEM -> null
		this is LowLevelCommand.EmergencyCancel -> HighLevelCommand.CancelRoute(routeId, emergency = true)
		else -> null
	}
