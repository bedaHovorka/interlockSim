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
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamReplayer
import cz.vutbr.fit.interlockSim.command.replay.ReplayFailure
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatchDecision

/**
 * The replay of a recorded LLM-arm run on the routed path (Issue #1482; command-model ADR part 1 §6), with no
 * dispatcher thread and no routing thread: [pipeline]'s routing thread is never started. At every control step,
 * on the simulation thread and before the applier drains, [feed] posts the batches the recording drained at this
 * tick ([CommandStreamReplayer]: translated again against the kept snapshot N, or the recorded commands of a stale
 * batch) to [pipeline]'s low-level queue, each command registered with a parent decision rebuilt from its
 * recorded high-level command (Issue #1588: the command itself). The applier's routed drain then carries them out
 * exactly as in the live run.
 *
 * @param recording the recorded stream
 * @param pipeline the replay run's routed pipeline, whose queue the applier drains
 * @param routeTable the route table the translator reads
 * @param replayTrainName the replay's name of the train generated as number n (1-based)
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class RoutedReplayFeeder(
	recording: CommandStreamRecording,
	private val pipeline: RoutedPipeline,
	routeTable: RouteTable,
	replayTrainName: (Int) -> String?
) {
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
	}

	private companion object {
		const val REPLAY_REASON = "replay"
	}
}

/**
 * The [DispatchDecision] a routed decision of today's vocabulary was before `toHighLevelCommand` (Issue #1482):
 * the inverse of that mapping, `null` for a command no decision maps to (the V2 commands).
 */
fun HighLevelCommand.toDispatchDecision(): DispatchDecision? =
	when (this) {
		is HighLevelCommand.ApproveTrain -> DispatchDecision.ApproveTrain(train)
		is HighLevelCommand.ReservePath -> DispatchDecision.ReservePath(train, fromSemaphoreName, toTargetName)
		is HighLevelCommand.RequestRoute -> DispatchDecision.RequestRoute(train, fromName, toName)
		is HighLevelCommand.CancelTrainRoutes -> DispatchDecision.ReleaseRoute(train)
		is HighLevelCommand.NoOp -> DispatchDecision.NoAction
		is HighLevelCommand.SetRoute,
		is HighLevelCommand.Reroute,
		is HighLevelCommand.CancelRoute,
		is HighLevelCommand.RenewRoute,
		is HighLevelCommand.HoldTrain,
		is HighLevelCommand.ReleaseHold -> null
	}

/**
 * Whether the routed drain can carry this recorded parent out (Issue #1588): a V1 command (it has a
 * [toDispatchDecision]) or one of the V2 commands built so far, `set_route`, `cancel_route` by id and
 * `renew_route`. `reroute`, `hold_train` and `release_hold` have no live producer on the LLM arm yet; a recording
 * that holds one stops the replay with [ReplayFailure.NoRoutedForm]. Public so the `replay` CLI refuses a recording
 * by the same predicate before any replay starts.
 */
fun HighLevelCommand.hasRoutedForm(): Boolean =
	toDispatchDecision() != null ||
		this is HighLevelCommand.SetRoute ||
		(this is HighLevelCommand.CancelRoute && !emergency) ||
		this is HighLevelCommand.RenewRoute
