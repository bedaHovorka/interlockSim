/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.replay.CommandCodec
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RailwayEvent
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventKind
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.TrainExit
import kotlinx.serialization.Serializable

/**
 * The run JSON form of a recorded command stream (Issue #1482, schema 22): [DispatcherRunSnapshot.commandStream].
 * Everything a replay needs ([header], [requestedEndTime], [trains], [commands]) and the railway outcome it must
 * reproduce ([outcome]). [toRecording] and [of] are inverse.
 *
 * @property header the replay header the running build must match
 * @property requestedEndTime the end time the run was started with, in simulated seconds
 * @property trains the run's process-wide train names in generation order
 * @property commands the drained commands, in seq order
 * @property outcome the canonical railway outcome
 * @property dispatcherModeAlwaysAuto whether the dispatcher mode stayed AUTO for the whole run (fix round 2); a record
 *   without it reads back as `null`, and its replay is refused
 * @since Issue #1482 (Goal 9B SP5.9)
 */
@Serializable
data class CommandStreamRecord(
	val header: ReplayHeaderRecord,
	val requestedEndTime: Double,
	val trains: List<String>,
	val commands: List<RecordedCommandRecord>,
	val outcome: ReplayOutcomeRecord,
	val dispatcherModeAlwaysAuto: Boolean? = null
) {
	/**
	 * The recording this record stores. Fails with an [IllegalArgumentException] when a stored value does not
	 * convert: an unknown command token, author or event kind, a truncated or overlong token list, a number that
	 * does not parse, and ticks a live run cannot stamp (D < 1, or P outside {D-1, D}; Issue #1788).
	 */
	fun toRecording(): CommandStreamRecording =
		CommandStreamRecording(
			header =
				ReplayHeader(
					schemaVersion = header.schemaVersion,
					kdiscoVersion = header.kdiscoVersion,
					seed = header.seed,
					dtMax = header.dtMax,
					networkFileHash = header.networkFileHash,
					controlStepSimSeconds = header.controlStepSimSeconds,
					stalenessBound = header.stalenessBound,
					build = header.build ?: ReplayHeaderRecord.UNRECORDED,
					platform = header.platform ?: ReplayHeaderRecord.UNRECORDED,
					idleBoundSimSeconds = header.idleBoundSimSeconds
				),
			requestedEndTime = requestedEndTime,
			trains = trains,
			commands = commands.map { it.toRecorded() },
			outcome =
				ReplayOutcome(
					events =
						outcome.events.map {
							RailwayEvent(it.simTime, RailwayEventKind.valueOf(it.kind), it.train, it.element, it.result)
						},
					figures = outcome.figures,
					exits = outcome.exits.map { TrainExit(it.train, it.inOut, it.simTime) },
					authorCounters = outcome.authorCounters
				),
			dispatcherModeAlwaysAuto = dispatcherModeAlwaysAuto
		)

	companion object {
		/** The record of [recording]. */
		fun of(recording: CommandStreamRecording): CommandStreamRecord {
			val header = recording.header
			return CommandStreamRecord(
				header =
					ReplayHeaderRecord(
						schemaVersion = header.schemaVersion,
						kdiscoVersion = header.kdiscoVersion,
						seed = header.seed,
						dtMax = header.dtMax,
						networkFileHash = header.networkFileHash,
						controlStepSimSeconds = header.controlStepSimSeconds,
						stalenessBound = header.stalenessBound,
						build = header.build,
						platform = header.platform,
						idleBoundSimSeconds = header.idleBoundSimSeconds
					),
				requestedEndTime = recording.requestedEndTime,
				trains = recording.trains,
				commands = recording.commands.map(RecordedCommandRecord::of),
				outcome =
					ReplayOutcomeRecord(
						events =
							recording.outcome.events.map {
								RailwayEventRecord(it.simTime, it.kind.name, it.train, it.element, it.result)
							},
						figures = recording.outcome.figures,
						exits = recording.outcome.exits.map { TrainExitRecord(it.train, it.inOut, it.simTime) },
						authorCounters = recording.outcome.authorCounters
					),
				dispatcherModeAlwaysAuto = recording.dispatcherModeAlwaysAuto
			)
		}
	}
}

/**
 * The run JSON form of a [ReplayHeader] (Issue #1482); the same fields, the same names. [build] and [platform] came
 * with fix round 1: a record without them reads back as [UNRECORDED], which no running build has, so its replay is
 * refused. [idleBoundSimSeconds] came with Issue #1575 inside schema 22: a record without it reads back as `null`,
 * which compares as [UNRECORDED], so its replay is refused too.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
@Serializable
data class ReplayHeaderRecord(
	val schemaVersion: Int,
	val kdiscoVersion: String,
	val seed: Long,
	val dtMax: Double,
	val networkFileHash: String,
	val controlStepSimSeconds: Double,
	val stalenessBound: Int,
	val build: String? = null,
	val platform: String? = null,
	val idleBoundSimSeconds: Double? = null
) {
	companion object {
		/** The build or platform of a record that did not store one. */
		const val UNRECORDED: String = ReplayHeader.UNRECORDED
	}
}

/**
 * One drained command of the stream (Issue #1482): `seq`, `cycleId`, O (`observedAt`), N (`snapshotAt`), D
 * (`drainedAt`) — the keys #1476 spelled —, the author, the parent position, the high-level command ([command])
 * and the low-level one ([lowLevel]) as [CommandCodec] tokens, and the result.
 *
 * Schema 24 (Issue #1484): [emergencyPostedTick], P of a command of the emergency channel (`null` for every other),
 * and a command of `EMERGENCY_SYSTEM` has no parent: [parentSeq] and [command] are `null` for it, and only for it.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
@Serializable
data class RecordedCommandRecord(
	val seq: Long,
	val cycleId: Long,
	val observedAt: Long,
	val snapshotAt: Long,
	val drainedAt: Long,
	val author: String?,
	val parentSeq: Long?,
	val command: List<String?>?,
	val lowLevel: List<String?>,
	val result: String,
	val emergencyPostedTick: Long? = null
) {
	/** The recorded command this record stores. */
	fun toRecorded(): RecordedCommand {
		val typedAuthor = author?.let(ActionAuthor::valueOf)
		return RecordedCommand(
			seq = seq,
			cycleId = cycleId,
			observedTick = observedAt,
			snapshotTick = snapshotAt,
			drainTick = drainedAt,
			author = typedAuthor,
			parentSeq = parentSeq,
			parent = command?.let(CommandCodec::decodeHighLevel),
			// A command with no parent (EMERGENCY_SYSTEM) has no position in a batch; its low-level form stores 0.
			command = CommandCodec.decodeLowLevel(lowLevel, typedAuthor, parentSeq ?: 0L),
			result = result,
			emergencyPostedTick = emergencyPostedTick
		)
	}

	companion object {
		/** The record of [recorded]. */
		fun of(recorded: RecordedCommand): RecordedCommandRecord =
			RecordedCommandRecord(
				seq = recorded.seq,
				cycleId = recorded.cycleId,
				observedAt = recorded.observedTick,
				snapshotAt = recorded.snapshotTick,
				drainedAt = recorded.drainTick,
				author = recorded.author?.name,
				parentSeq = recorded.parentSeq,
				command = recorded.parent?.let { CommandCodec.encode(it) },
				lowLevel = CommandCodec.encode(recorded.command),
				result = recorded.result,
				emergencyPostedTick = recorded.emergencyPostedTick
			)
	}
}

/**
 * The run JSON form of a [ReplayOutcome] (Issue #1482).
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
@Serializable
data class ReplayOutcomeRecord(
	val events: List<RailwayEventRecord>,
	val figures: Map<String, String>,
	val exits: List<TrainExitRecord>,
	val authorCounters: Map<String, Long>
)

/**
 * One canonical railway event, `(simTime, kind, train, element, result)` (Issue #1482).
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
@Serializable
data class RailwayEventRecord(
	val simTime: Double,
	val kind: String,
	val train: String,
	val element: String,
	val result: String
)

/**
 * One train's exit: its generation ordinal name, the InOut and the time (Issue #1482).
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
@Serializable
data class TrainExitRecord(
	val train: String,
	val inOut: String,
	val simTime: Double
)
