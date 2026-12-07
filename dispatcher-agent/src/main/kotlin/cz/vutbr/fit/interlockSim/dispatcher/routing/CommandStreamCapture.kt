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
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventLog
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord

/**
 * The recording side of Issue #1482 for one run of the LLM arm's routed path: the canonical railway event log of
 * the run ([log], attached at construction, so build it before `run()`) and, at run end, the
 * [CommandStreamRecording] of [pipeline]'s stamps ([recording]).
 *
 * The arm's drain feeds [onCommit] (the applier's `commitObserver`), so every drained command is a railway event
 * too. The same capture serves a replay ([RoutedReplayFeeder]), whose drain is the same applier's.
 *
 * @param env the run's environment
 * @param pipeline the run's routed pipeline, whose stamps are the stream
 * @param header the replay header of the run (its generator seed and network file)
 * @param requestedEndTime the run's end time, in simulated seconds
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class CommandStreamCapture(
	env: SimulationEnvironment,
	val pipeline: RoutedPipeline,
	val header: ReplayHeader,
	val requestedEndTime: Double
) {
	/** The canonical railway event log of the run. */
	val log: RailwayEventLog = RailwayEventLog(env).also { it.attach() }

	/** The drain's commit observer: every drained command becomes a railway event. */
	fun onCommit(commit: CommandCommit) = log.onCommit(commit)

	/**
	 * The run's recording, with the railway figures of [record] (`null` when the run delivered no run end). A
	 * stamp without a parent (a decision with no command form) has nothing to replay and is left out.
	 */
	fun recording(record: RunRecord?): CommandStreamRecording =
		CommandStreamRecording(
			header = header,
			requestedEndTime = requestedEndTime,
			trains = log.generatedTrains(),
			commands =
				pipeline.stamps.stamps().mapNotNull { stamp ->
					stamp.parent?.let { parent ->
						RecordedCommand.of(
							stamp.seq,
							CommandCommit(
								stamp.cycleId,
								stamp.observedTick,
								stamp.snapshotTick,
								stamp.drainTick,
								stamp.command,
								stamp.result
							),
							parent
						)
					}
				},
			outcome = ReplayOutcome.of(log, record)
		)

	/**
	 * The cycles the run ended with still handed over or queued (ADR part 1 §3.2, undrained). Call it after the
	 * run: it empties the low-level queue, which no drain reads any more.
	 */
	fun undrainedCycles(): Long = (pipeline.queue.drain().size + pipeline.handOff.pendingBatches()).toLong()
}
