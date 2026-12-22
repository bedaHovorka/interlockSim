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

import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable

/**
 * The replay's kept snapshots (ADR part 1 §3.1): the last [capacity] published snapshots, K + 1 of them, so a
 * drain at D finds every snapshot N with D − N ≤ K. The live run keeps no ring buffer.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class SnapshotRingBuffer(
	val capacity: Int = LowLevelDrain.STALENESS_BOUND_STEPS + 1
) {
	init {
		require(capacity >= 1) { "The ring buffer keeps at least one snapshot; got $capacity" }
	}

	private val kept = ArrayDeque<DispatchLoopSnapshot>()

	/** Keeps [snapshot], dropping the oldest one when the buffer is full. */
	fun push(snapshot: DispatchLoopSnapshot) {
		if (kept.size == capacity) kept.removeFirst()
		kept.addLast(snapshot)
	}

	/** The kept snapshot of tick [tick], or `null` when it is not (or no longer) kept. */
	fun at(tick: Long): DispatchLoopSnapshot? = kept.firstOrNull { it.tick == tick }

	/** The ticks of the kept snapshots, oldest first. */
	fun ticks(): List<Long> = kept.map { it.tick }
}

/**
 * Why a replay could not go on (Issue #1482). A replay never falls back to live state.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
sealed interface ReplayFailure {
	/** The English description. */
	val message: String

	/** The snapshot N of a non-stale batch drained at D was not in the ring buffer. */
	data class MissingSnapshot(
		val cycleId: Long,
		val snapshotTick: Long,
		val drainTick: Long,
		val keptTicks: List<Long>
	) : ReplayFailure {
		override val message: String
			get() =
				"Replay failed: cycle $cycleId needs snapshot N=$snapshotTick at drain D=$drainTick, " +
					"but the ring buffer keeps only ticks $keptTicks"
	}

	/**
	 * A batch of cycle [cycleId] drained at [drainTick] holds [command], which the routed path cannot carry out: no
	 * decision maps to it (a hold or a V2 command; Issue #1483). A routed run cannot record one, so the recording
	 * was not made by it.
	 */
	data class NoRoutedForm(
		val cycleId: Long,
		val drainTick: Long,
		val command: String
	) : ReplayFailure {
		override val message: String
			get() =
				"Replay failed: cycle $cycleId drained at D=$drainTick holds $command, which has no decision form on " +
					"the routed path; a routed run cannot have recorded it"
	}

	/**
	 * The recording drained a command of the emergency channel at [drainTick], but the replay arm has no emergency
	 * queue to put it back on (Issue #1735).
	 */
	data class NoEmergencyChannel(
		val drainTick: Long
	) : ReplayFailure {
		override val message: String
			get() =
				"Replay failed: the recording drained a command of the emergency channel at D=$drainTick, " +
					"but the replay arm has no emergency queue to put it back on"
	}
}

/**
 * One batch the replay posts for the drain of its tick: the low-level [batch] and, for each of its commands, the
 * high-level command it was translated from ([parents], in the same order).
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class ReplayBatch(
	val batch: LowLevelBatch,
	val parents: List<HighLevelCommand>
)

/**
 * The replay of a recorded command stream (Issue #1482; command-model ADR part 1 §6). No dispatcher thread and no
 * routing thread: on the simulation thread, at every control step, [dueAt] keeps the tick's published snapshot in
 * the [SnapshotRingBuffer] and returns the batches the recording drained at this tick D, in seq order, for the
 * arm's drain to take:
 *
 * - a batch with D − N ≤ K is translated again, command by command as the routing thread translates it
 *   (author, cycle id, O and parent position as recorded), against the kept snapshot N;
 * - a stale batch (D − N > K) needs no snapshot: its recorded low-level commands are posted as they were, and the
 *   drain refuses them as `STALE_SNAPSHOT` from N and D.
 *
 * The recorded train names are those of the recording's process; the replay's trains have other names, so every
 * command is mapped by generation ordinal ([CommandStreamRecording.trains] to [replayTrainName]). A missing
 * snapshot stops the replay ([failure]): from then on nothing more is posted.
 *
 * @param recording the recorded stream
 * @param routeTable the route table the translator reads
 * @param replayTrainName the replay's name of the train generated as number n (1-based), `null` before it is
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class CommandStreamReplayer(
	private val recording: CommandStreamRecording,
	private val routeTable: RouteTable,
	private val replayTrainName: (Int) -> String?,
	private val stalenessBound: Int = LowLevelDrain.STALENESS_BOUND_STEPS
) {
	private val ring = SnapshotRingBuffer(stalenessBound + 1)
	private val byDrain: Map<Long, List<RecordedCommand>> = recording.commands.groupBy { it.drainTick }
	private val ordinalByRecordedName: Map<String, Int> =
		recording.trains.withIndex().associate { (index, name) -> name to index + 1 }

	/** Why the replay stopped, or `null` while it runs. */
	var failure: ReplayFailure? = null
		private set

	/** Keeps [snapshot] and returns the batches the recording drained at its tick, in seq order. */
	fun dueAt(snapshot: DispatchLoopSnapshot): List<ReplayBatch> {
		ring.push(snapshot)
		if (failure != null) return emptyList()
		val due = byDrain[snapshot.tick]?.filter { it.emergencyPostedTick == null } ?: return emptyList()
		if (due.isEmpty()) return emptyList()
		val batches = mutableListOf<ReplayBatch>()
		for (group in batchesOf(due)) {
			val batch = replay(group, snapshot.tick) ?: return emptyList()
			batches += batch
		}
		return batches
	}

	/**
	 * The commands of the emergency channel the recording drained at [tick] (Issue #1484; ADR part 1 §6): in seq
	 * order, renamed, each with its cycle (`null` for a command of `EMERGENCY_SYSTEM`). Kept as the #1484 accessor's
	 * public shape (the #1735 review round). This shape carries no post tick P: reposting from it re-stamps P, and the
	 * stream no longer equals the recording - [repostEmergency] is the accessor a repost goes through, and it feeds
	 * each record its recorded P too.
	 */
	fun emergencyDueAt(tick: Long): List<Pair<LowLevelCommand, EmergencyCycle?>> =
		emergencyPostsAt(tick).map { it.command to it.cycle }

	/**
	 * Puts the commands of the emergency channel the recording drained at [tick] back on [queue] ([emergencyDueAt];
	 * Issue #1484; ADR part 1 §6): at their D with no snapshot, renamed, in seq order, each with its cycle (`null` for
	 * a command of `EMERGENCY_SYSTEM`) and its recorded post tick P, so that the replayed stream equals the recorded
	 * one. Call it at the same drain as [dueAt], after the routed batches are posted.
	 */
	fun repostEmergency(
		tick: Long,
		queue: EmergencyCommandQueue
	) {
		repostEmergency(tick) { queue }
	}

	/**
	 * [repostEmergency] for a replay arm whose emergency queue may be absent ([queue] gives `null`): a recording that
	 * holds an emergency command at [tick] then stops the replay with [ReplayFailure.NoEmergencyChannel] (Issue #1735).
	 */
	fun repostEmergency(
		tick: Long,
		queue: () -> EmergencyCommandQueue?
	) {
		val due = emergencyPostsAt(tick)
		if (due.isEmpty()) return
		val target = queue()
		if (target == null) {
			failure = ReplayFailure.NoEmergencyChannel(tick)
			return
		}
		due.forEach { target.replayPost(it.command, it.cycle, it.postedTick) }
	}

	/** One recorded emergency command to put back: the command, its cycle and its recorded post tick P. */
	private class EmergencyReplayPost(
		val command: LowLevelCommand,
		val cycle: EmergencyCycle?,
		val postedTick: Long
	)

	private fun emergencyPostsAt(tick: Long): List<EmergencyReplayPost> {
		if (failure != null) return emptyList()
		return byDrain[tick]
			.orEmpty()
			.filter { it.isEmergency }
			.sortedBy { it.seq }
			.map { recorded ->
				val cycle =
					EmergencyCycle(recorded.cycleId, recorded.observedTick, recorded.snapshotTick)
						.takeIf { recorded.cycleId != EmergencyCycle.SYSTEM_CYCLE_ID }
				EmergencyReplayPost(recorded.command.renamed(::rename), cycle, checkNotNull(recorded.emergencyPostedTick))
			}
	}

	/**
	 * The batch [group] drained at [drainTick]: posted as recorded when stale ([staleBatch]), else translated again
	 * against its kept snapshot N ([retranslatedBatch]). `null`, with [failure] set, when N is not kept.
	 */
	private fun replay(
		group: List<RecordedCommand>,
		drainTick: Long
	): ReplayBatch? {
		val first = group.first()
		if (drainTick - first.snapshotTick > stalenessBound) return staleBatch(group)
		val snapshot = ring.at(first.snapshotTick)
		if (snapshot == null) {
			failure = ReplayFailure.MissingSnapshot(first.cycleId, first.snapshotTick, drainTick, ring.ticks())
			return null
		}
		return retranslatedBatch(group, snapshot)
	}

	/** A stale batch needs no snapshot: its recorded commands, renamed, for the drain to refuse `STALE_SNAPSHOT`. */
	private fun staleBatch(group: List<RecordedCommand>): ReplayBatch {
		val first = group.first()
		return ReplayBatch(
			LowLevelBatch(first.cycleId, first.observedTick, first.snapshotTick, group.map { it.command.renamed(::rename) }),
			group.map { recordedParent(it).renamed(::rename) }
		)
	}

	/** A non-stale batch translated again against [snapshot], parent by parent, as the routing thread translated it. */
	private fun retranslatedBatch(
		group: List<RecordedCommand>,
		snapshot: DispatchLoopSnapshot
	): ReplayBatch {
		val first = group.first()
		val commands = mutableListOf<LowLevelCommand>()
		val parents = mutableListOf<HighLevelCommand>()
		for (parent in group.distinctBy { it.parentSeq }) {
			val (command, translated) = translateParent(snapshot, parent)
			commands += translated
			repeat(translated.size) { parents += command }
		}
		return ReplayBatch(LowLevelBatch(first.cycleId, first.observedTick, first.snapshotTick, commands), parents)
	}

	/**
	 * The renamed high-level parent of [parent] and the low-level commands it translates to against [snapshot], with
	 * the recorded author, cycle id, O and parent position.
	 */
	private fun translateParent(
		snapshot: DispatchLoopSnapshot,
		parent: RecordedCommand
	): Pair<HighLevelCommand, List<LowLevelCommand>> {
		val command = recordedParent(parent).renamed(::rename)
		val translated =
			CommandTranslator
				.translate(
					snapshot,
					routeTable,
					listOf(command),
					parent.author,
					parent.cycleId,
					observedTick = parent.observedTick,
					firstParentSeq = checkNotNull(parent.parentSeq)
				).batch.commands
		return command to translated
	}

	/** The parent of a command of the main queue: every one has one; only an `EMERGENCY_SYSTEM` command has none. */
	private fun recordedParent(recorded: RecordedCommand): HighLevelCommand =
		checkNotNull(recorded.parent) { "Recorded command ${recorded.seq} of the main queue has no parent" }

	/** [due] split into its batches: consecutive commands of one cycle, O and N, in seq order. */
	private fun batchesOf(due: List<RecordedCommand>): List<List<RecordedCommand>> {
		val groups = mutableListOf<MutableList<RecordedCommand>>()
		for (command in due.sortedBy { it.seq }) {
			val last = groups.lastOrNull()?.last()
			if (last != null &&
				last.cycleId == command.cycleId &&
				last.snapshotTick == command.snapshotTick &&
				last.observedTick == command.observedTick
			) {
				groups.last() += command
			} else {
				groups += mutableListOf(command)
			}
		}
		return groups
	}

	private fun rename(recordedName: String): String =
		ordinalByRecordedName[recordedName]?.let(replayTrainName) ?: recordedName
}

/** [this] with every train name passed through [rename]. */
fun HighLevelCommand.renamed(rename: (String) -> String): HighLevelCommand =
	when (this) {
		is HighLevelCommand.ApproveTrain -> copy(train = rename(train))
		is HighLevelCommand.SetRoute -> copy(train = rename(train))
		is HighLevelCommand.Reroute -> copy(train = rename(train))
		is HighLevelCommand.CancelRoute -> this
		is HighLevelCommand.RenewRoute -> this
		is HighLevelCommand.HoldTrain -> copy(train = rename(train), forTrain = rename(forTrain))
		is HighLevelCommand.ReleaseHold -> copy(train = rename(train))
		is HighLevelCommand.NoOp -> this
		is HighLevelCommand.RequestRoute -> copy(train = rename(train))
		is HighLevelCommand.CancelTrainRoutes -> copy(train = rename(train))
		is HighLevelCommand.ReservePath -> copy(train = rename(train))
	}

/** [this] with every train name passed through [rename]. */
fun LowLevelCommand.renamed(rename: (String) -> String): LowLevelCommand =
	when (this) {
		is LowLevelCommand.SetRoute -> copy(train = rename(train))
		is LowLevelCommand.ReleaseRoute -> this
		is LowLevelCommand.ReleaseTrainRoutes -> copy(train = rename(train))
		is LowLevelCommand.RequestTrainRoute -> copy(train = rename(train))
		is LowLevelCommand.RenewRoute -> this
		is LowLevelCommand.AdmitTrain -> copy(train = rename(train))
		is LowLevelCommand.Hold -> copy(train = rename(train), release = release.renamed(rename))
		is LowLevelCommand.ReleaseHold -> copy(train = rename(train))
		is LowLevelCommand.SetSwitch -> this
		is LowLevelCommand.EmergencyCancel -> this
		is LowLevelCommand.EmergencyHold -> copy(train = rename(train))
	}

private fun HoldRelease.renamed(rename: (String) -> String): HoldRelease =
	if (this is HoldRelease.AfterTrainClears) copy(trainId = rename(trainId)) else this
