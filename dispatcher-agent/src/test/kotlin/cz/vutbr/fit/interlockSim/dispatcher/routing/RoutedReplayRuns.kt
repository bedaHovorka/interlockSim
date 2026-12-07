/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): record a threaded shuntingLoop run of the LLM arm's routed path, and replay it.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.BuiltinNetworks
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures

/**
 * `shuntingLoop` runs of the LLM arm's routed path (Issue #1482), wired as `RoutedShuntingLoopStampsTest` wires
 * them: the rule-based planner on the dispatcher thread, the real routing thread, the applier's routed drain on the
 * simulation thread, paced in lock-step by a [RoutedLockStep] so a recording depends on its seed and not on machine
 * speed. [record] records one; [replay] re-simulates a recording with no dispatcher thread and no routing thread
 * ([RoutedReplayFeeder]) through the same applier.
 *
 * @param newContext a fresh `vyhybna.xml` context per run
 * @param endTime the end time of every run, in simulated seconds
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class RoutedReplayRuns(
	private val newContext: () -> DefaultSimulationContext = { TestFixtures.newShuntingSimulationContext() },
	private val endTime: Long = END_TIME
) {
	/** The header of the running build. */
	fun runningHeader(): ReplayHeader = ReplayHeader.running(seed = 0L, networkXml = BuiltinNetworks.VYHYBNA_XML)

	/** Records one run with the seeded routing-thread delays of [seed] (see [RoutedLockStep]). */
	fun recordWithDelays(
		seed: Long,
		recorder: DispatcherRunRecorder? = null
	): CommandStreamRecording = record(RoutedLockStep(delaySeed = seed), recorder)

	/**
	 * Records one run paced by [lockStep]. With [recorder] the applier reports every action outcome to it, and the
	 * run's stream is recorded into it at the end.
	 */
	fun record(
		lockStep: RoutedLockStep = RoutedLockStep(),
		recorder: DispatcherRunRecorder? = null
	): CommandStreamRecording {
		val context = newContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime)
		val pipeline = RoutedPipeline(snapshotSource = loop::latestDispatchLoopSnapshot, hooks = lockStep.hooks)
		val capture = CommandStreamCapture(context, pipeline, runningHeader(), endTime.toDouble())
		val oldQueue = ActuatorCommandQueue()
		val applier = applier(context, loop, oldQueue, pipeline, capture, recorder)
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		val signal = DefaultSnapshotSignal()
		val driver =
			AgentLoopDriver(
				perceptionPort = perception,
				planner = lockStep.planner(RuleBasedPlanAdapter(RuleBasedDispatcher(loop.stationCapacity))),
				commandQueue = oldQueue,
				controller = NoOpSimulationController,
				dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(loop::getLatestObservation),
				snapshotSignal = signal,
				isSimActive = loop::isSimActive,
				cycleHandOff = pipeline.handOff
			)
		loop.snapshotCaptureHook = perception::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				lockStep.publish(loop.getLatestObservation().tick)
				applier.onControlStep()
				lockStep.step(signal)
			}
		loop.agentDriverAction = {
			pipeline.start()
			try {
				while (loop.isSimActive()) {
					if (driver.runCycle()) lockStep.cycleDone()
				}
			} finally {
				pipeline.close()
			}
		}
		context.setMainProcess(loop)
		context.run()
		lockStep.end()
		val record = context.getMetricsServices().getMetricsCollectionService().runRecord()
		return capture.recording(record).also { recorder?.recordCommandStream(it, capture.undrainedCycles()) }
	}

	/** Replays [recording]: refused on a header mismatch, else re-simulated and compared. */
	fun replay(
		recording: CommandStreamRecording,
		running: ReplayHeader = runningHeader()
	): ReplayVerdict {
		recording.header.firstMismatch(running)?.let { return ReplayVerdict.Refused(it) }
		val context = newContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, recording.requestedEndTime.toLong())
		val pipeline = RoutedPipeline(snapshotSource = loop::latestDispatchLoopSnapshot)
		val capture = CommandStreamCapture(context, pipeline, recording.header, recording.requestedEndTime)
		val applier = applier(context, loop, ActuatorCommandQueue(), pipeline, capture)
		val feeder = RoutedReplayFeeder(recording, pipeline, RouteTable.EMPTY, capture.log::nameOf)
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				feeder.feed(loop.latestDispatchLoopSnapshot())
				applier.onControlStep()
			}
		context.setMainProcess(loop)
		context.run()
		val replayed = capture.recording(context.getMetricsServices().getMetricsCollectionService().runRecord())
		return ReplayVerdict.of(recording.outcome, replayed.outcome, feeder.failure)
	}

	private fun applier(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		oldQueue: ActuatorCommandQueue,
		pipeline: RoutedPipeline,
		capture: CommandStreamCapture,
		recorder: DispatcherRunRecorder? = null
	): DispatchDecisionApplier =
		DispatchDecisionApplier(
			queue = oldQueue,
			networkActuator = DefaultNetworkActuatorPort(env = context),
			onApproveTrain = loop::approveQueuedTrain,
			activeTrainCountProvider = { loop.getApprovedTrains().size },
			maxConcurrentTrains = loop.stationCapacity,
			onBlockTransition = loop::incrementBlockTransition,
			onFailedReservation = loop::incrementFailedReservation,
			snapshotSource = loop::latestDispatchLoopSnapshot,
			commitObserver = capture::onCommit,
			actionOutcomeSink = recorder?.let { sink -> ActionOutcomeSink { sink.onActionOutcome(it) } },
			routed = pipeline
		)

	companion object {
		/** The end time of a run, in simulated seconds. */
		const val END_TIME: Long = 120L
	}
}
