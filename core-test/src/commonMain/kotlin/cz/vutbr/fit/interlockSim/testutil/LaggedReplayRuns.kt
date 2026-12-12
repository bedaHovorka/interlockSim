/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Test utility: record a lagged inline run and replay it (Issue #1482, ADR part 1 §6)
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecorder
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamReplayer
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventLog
import cz.vutbr.fit.interlockSim.command.replay.ReplayBatch
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.applyInlineCommit

/**
 * Records `shuntingLoop`-style runs driven by a [HighLevelCommandSource] through the test-only
 * [LaggedInlinePipeline] (translate at N, drain at D = N + lag), and replays them with no dispatcher thread
 * through [CommandStreamReplayer] (Issue #1482, ADR part 1 §6). Record and replay run one after the other on the
 * calling thread, never in parallel (kDisco F7 on linuxX64).
 *
 * @param newContext a fresh simulation context of the network [networkXml] for each run
 * @param networkXml the network XML text, hashed into the replay header
 * @param endTime the end time of every run, in simulated seconds
 * @param seed the train generator's seed
 * @param routeTable the route table of a run's context (the #1471 table for V2 commands; empty by default)
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class LaggedReplayRuns(
	private val newContext: () -> DefaultSimulationContext,
	private val networkXml: String,
	private val endTime: Long = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME,
	private val seed: Long = 0L,
	private val routeTable: (DefaultSimulationContext) -> RouteTable = { RouteTable.EMPTY }
) {
	/**
	 * The header of the running build for these runs. These runs arm no idle-work trigger; the header pins the
	 * default bound (Issue #1575).
	 */
	fun runningHeader(): ReplayHeader =
		ReplayHeader.running(seed, networkXml, IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS)

	/** Runs [source] with lag [lag] and returns its recording. */
	fun record(
		source: HighLevelCommandSource,
		lag: Int
	): CommandStreamRecording {
		val context = newContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime, seed = seed)
		val log = RailwayEventLog(context).also { it.attach() }
		val recorder = CommandStreamRecorder()
		val commandsByTick = mutableMapOf<Long, List<HighLevelCommand>>()
		val remembering =
			HighLevelCommandSource { observation ->
				source.commandsAt(observation).also { commandsByTick[observation.tick] = it }
			}
		wireLaggedCommandSource(context, loop, remembering, lag, routeTable(context)) { commit ->
			// Issue #1484: a command of EMERGENCY_SYSTEM belongs to no cycle and has no parent.
			val parent =
				commandsByTick[commit.cycleId]
					?.takeIf { commit.command.author != ActionAuthor.EMERGENCY_SYSTEM }
					?.get(commit.command.parentSeq.toInt())
			recorder.record(commit, parent)
			log.onCommit(commit)
		}
		context.setMainProcess(loop)
		context.run()
		return CommandStreamRecording(
			header = runningHeader(),
			requestedEndTime = endTime.toDouble(),
			trains = log.generatedTrains(),
			commands = recorder.commands(),
			outcome = ReplayOutcome.of(log, context.getMetricsServices().getMetricsCollectionService().runRecord())
		)
	}

	/**
	 * Replays [recording]: refused when its header differs from [running], else re-simulated with the recorded
	 * commands translated again at their drains, and compared with the recorded outcome. [onDue] sees every batch
	 * the replay posts, with the snapshot of its drain tick D.
	 */
	fun replay(
		recording: CommandStreamRecording,
		running: ReplayHeader = runningHeader(),
		onDue: (ReplayBatch, DispatchLoopSnapshot) -> Unit = { _, _ -> }
	): ReplayVerdict {
		recording.header.firstMismatch(running)?.let { return ReplayVerdict.Refused(it) }
		val context = newContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, recording.requestedEndTime.toLong(), seed = recording.header.seed)
		val log = RailwayEventLog(context).also { it.attach() }
		val table = routeTable(context)
		val replayer = CommandStreamReplayer(recording, table, log::nameOf)
		val queue = LowLevelCommandQueue()
		// The executor of the recording seam (wireLaggedCommandSource): the fail-closed switch reader and the hold
		// port on the same actuator (Issue #1483), so a recorded hold is carried out the same way on replay.
		// Built by the shared factory (Issue #1582).
		val execution =
			armCommandExecution(
				env = context,
				routeTable = table,
				actuator = DefaultNetworkActuatorPort(env = context),
				loop =
					ArmLoopHooks(
						admitTrain = loop::approveQueuedTrain,
						approvedTrains = loop::getApprovedTrains,
						snapshotSource = loop::latestDispatchLoopSnapshot,
						installHoldEvaluator = { loop.holdEvaluator = it }
					),
				// Issue #1580: no idle-work step here, so the hold port gets the hold clock.
				idleWatchdogStepArmed = false
			)
		val drain = LowLevelDrain(queue, execution.executor, emergency = execution.emergencyChannel)
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				val planning = loop.latestDispatchLoopSnapshot()
				replayer.dueAt(planning).forEach {
					onDue(it, planning)
					queue.post(it.batch)
				}
				// Issue #1484: the recorded emergency commands go back on the emergency channel at their D.
				replayer.repostEmergency(planning.tick, execution.emergencyQueue)
				drain.drainAt(planning.tick) { commit ->
					log.onCommit(commit)
					loop.applyInlineCommit(commit)
				}
			}
		context.setMainProcess(loop)
		context.run()
		val replayed = ReplayOutcome.of(log, context.getMetricsServices().getMetricsCollectionService().runRecord())
		return ReplayVerdict.of(recording.outcome, replayed, replayer.failure)
	}
}
