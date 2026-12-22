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
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamReplayer
import cz.vutbr.fit.interlockSim.command.replay.ReplayFailure
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.isDecisionFamily
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable

/**
 * The replay of a recorded LLM-arm run on the routed path (Issue #1482; command-model ADR part 1 §6), with no
 * dispatcher thread and no routing thread: [pipeline]'s routing thread is never started. At every control step,
 * on the simulation thread and before the applier drains, [feed] posts the batches the recording drained at this
 * tick ([CommandStreamReplayer]: translated again against the kept snapshot N, or the recorded commands of a stale
 * batch) to [pipeline]'s low-level queue, each command registered with a parent decision rebuilt from its
 * recorded high-level command (Issue #1588: the command itself). The applier's routed drain then carries them out
 * exactly as in the live run. A recorded command of the emergency channel is put back on the arm's emergency queue at
 * its recorded drain tick, with no snapshot and no routed parent ([emergencyQueue], Issue #1735), so the replayed
 * railway outcome equals the recorded one.
 *
 * @param recording the recorded stream
 * @param pipeline the replay run's routed pipeline, whose queue the applier drains
 * @param routeTable the route table the translator reads
 * @param replayTrainName the replay's name of the train generated as number n (1-based)
 * @param emergencyQueue the arm's emergency queue, read at each [feed] (the applier that owns it is built after this
 *   feeder); `null` (or a source that gives `null`) when the arm has none, and then a recorded emergency command stops
 *   the replay with [ReplayFailure.NoEmergencyChannel]
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class RoutedReplayFeeder(
	recording: CommandStreamRecording,
	private val pipeline: RoutedPipeline,
	routeTable: RouteTable,
	replayTrainName: (Int) -> String?,
	private val emergencyQueue: () -> EmergencyCommandQueue? = { null }
) {
	/** Kept for the call-site shapes of Issue #1482 (the #1735 review round); the default already means no queue. */
	constructor(
		recording: CommandStreamRecording,
		pipeline: RoutedPipeline,
		routeTable: RouteTable,
		replayTrainName: (Int) -> String?
	) : this(recording, pipeline, routeTable, replayTrainName, { null })

	private val replayer = CommandStreamReplayer(recording, routeTable, replayTrainName)
	private var commandIds = 0L
	private var noRoutedForm: ReplayFailure? = null

	/** Why the replay stopped, or `null` while it runs. */
	val failure: ReplayFailure? get() = noRoutedForm ?: replayer.failure

	/**
	 * Posts the batches the recording drained at [snapshot]'s tick; call it before the applier's drain. A batch with
	 * a command the routed drain cannot carry out ([hasRoutedForm]: a hold or a reroute, Issue #1483) stops the
	 * replay with
	 * [ReplayFailure.NoRoutedForm] before anything of it is posted, never with an exception on the simulation thread.
	 */
	fun feed(snapshot: DispatchLoopSnapshot) {
		if (noRoutedForm != null) return
		for (due in replayer.dueAt(snapshot)) {
			val missing = due.parents.indexOfFirst { !it.hasRoutedForm() }
			if (missing >= 0) {
				noRoutedForm = ReplayFailure.NoRoutedForm(due.batch.cycleId, snapshot.tick, due.parents[missing].toString())
				return
			}
			due.batch.commands.forEachIndexed { index, command ->
				val parent = due.parents[index]
				val author = command.author ?: ActionAuthor.LLM
				val correlation =
					CommandCorrelationMap.CommandAndTick(CommandId(++commandIds), due.batch.cycleId, author, REPLAY_REASON)
				pipeline.ledger.register(command, RoutedDecision(parent, correlation))
			}
			pipeline.queue.post(due.batch)
		}
		// Issue #1735: after the batches; the drain takes the emergency queue first either way.
		replayer.repostEmergency(snapshot.tick, emergencyQueue)
	}

	private companion object {
		const val REPLAY_REASON = "replay"
	}
}

/**
 * Whether the routed drain can carry this recorded parent out (Issue #1588): a command of the V1 decision family
 * ([isDecisionFamily]) or one of the V2 commands built so far, `set_route`, `cancel_route` by id and
 * `renew_route`. `reroute`, `hold_train` and `release_hold` have no live producer on the LLM arm yet; a recording
 * that holds one stops the replay with [ReplayFailure.NoRoutedForm]. Public so the `replay` CLI refuses a recording
 * by the same predicate before any replay starts.
 */
fun HighLevelCommand.hasRoutedForm(): Boolean =
	isDecisionFamily() ||
		this is HighLevelCommand.SetRoute ||
		(this is HighLevelCommand.CancelRoute && !emergency) ||
		this is HighLevelCommand.RenewRoute
