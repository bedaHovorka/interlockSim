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
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherQueueGauge
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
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
	fun runningHeader(): ReplayHeader =
		ReplayHeader.running(
			seed = 0L,
			networkXml = BuiltinNetworks.VYHYBNA_XML,
			idleBoundSimSeconds = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
		)

	/** Records one run with the seeded routing-thread delays of [seed] (see [RoutedLockStep]). */
	fun recordWithDelays(
		seed: Long,
		recorder: DispatcherRunRecorder? = null
	): CommandStreamRecording = record(RoutedLockStep(delaySeed = seed), recorder)

	/**
	 * Records one run paced by [lockStep]. With [recorder] the applier reports every action outcome to it, and the
	 * run's stream is recorded into it at the end. [planner] builds the dispatcher thread's planner for the run's
	 * loop; the default is the rule-based planner (Issue #1620 adds the #1479 scripted source). [runRecordSink] gets
	 * the run record of the run's end. [plannerAuthor] is the author the driver credits [planner]'s decisions to: the
	 * rule-based planner's `RULE_BASED` by default, `LLM` for the scripted twin of the LLM arm (Issue #1620).
	 */
	fun record(
		lockStep: RoutedLockStep = RoutedLockStep(),
		recorder: DispatcherRunRecorder? = null,
		queueGauge: DispatcherQueueGauge? = null,
		planner: (ShuntingLoop) -> DispatcherPlanner = ::ruleBasedPlanner,
		runRecordSink: (RunRecord) -> Unit = {},
		plannerAuthor: ActionAuthor = ActionAuthor.RULE_BASED
	): CommandStreamRecording =
		withNewLoop(endTime) { context, loop ->
			// Issue #1588: the table built at wiring, as the LLM arm builds it, before the routing thread starts.
			val table = buildRouteTable(context)
			val pipeline =
				RoutedPipeline(
					snapshotSource = loop::latestDispatchLoopSnapshot,
					routeTable = table,
					hooks = lockStep.hooks
				)
			val capture = CommandStreamCapture(context, pipeline, runningHeader(), endTime.toDouble())
			val oldQueue = DirectDecisionHandOff()
			val applier = applier(context, loop, oldQueue, pipeline, table, capture, recorder)
			val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
			val signal = DefaultSnapshotSignal()
			val dispatcherPlanner = lockStep.planner(planner(loop))
			val driver = recordingDriver(loop, pipeline, oldQueue, dispatcherPlanner, perception, signal, plannerAuthor)
			queueGauge?.attach(pipeline.handOff, pipeline.queue, emergency = null)
			wireRecordingSteps(loop, perception, lockStep, applier, signal, queueGauge)
			val runtime = DispatcherRuntime()
			runtime.install(routed = pipeline, driverAction = recordingDriverAction(runtime, driver, lockStep))
			finishRecording(context, loop, capture, lockStep, recorder, runtime, runRecordSink)
		}

	/** Replays [recording]: refused on a header mismatch, else re-simulated and compared. */
	fun replay(
		recording: CommandStreamRecording,
		running: ReplayHeader = runningHeader(),
		queueGauge: DispatcherQueueGauge? = null
	): ReplayVerdict {
		recording.header.firstMismatch(running)?.let { return ReplayVerdict.Refused(it) }
		return withNewLoop(recording.requestedEndTime.toLong()) { context, loop ->
			// Issue #1588: one table for the replay's pipeline and its feeder, built at wiring as the LLM arm does.
			val table = buildRouteTable(context)
			val pipeline = RoutedPipeline(snapshotSource = loop::latestDispatchLoopSnapshot, routeTable = table)
			val capture = CommandStreamCapture(context, pipeline, recording.header, recording.requestedEndTime)
			val applier = applier(context, loop, DirectDecisionHandOff(), pipeline, table, capture)
			val feeder = RoutedReplayFeeder(recording, pipeline, table, capture.log::nameOf)
			queueGauge?.attach(pipeline.handOff, pipeline.queue, emergency = null)
			wireReplaySteps(context, loop, feeder, applier, queueGauge)
			context.setMainProcess(loop)
			context.run()
			val replayed = capture.recording(context.getMetricsServices().getMetricsCollectionService().runRecord())
			ReplayVerdict.of(recording.outcome, replayed.outcome, feeder.failure)
		}
	}

	/**
	 * Runs [block] on a fresh context with its InOuts read and a `shuntingLoop` on it that ends at [end], then closes
	 * the context (its Koin scope), as the retired determinism runner did with `use`.
	 */
	private fun <T> withNewLoop(
		end: Long,
		block: (DefaultSimulationContext, ShuntingLoop) -> T
	): T =
		newContext().use { context ->
			context.getInOuts()
			block(context, ShuntingLoop(context, end))
		}

	/**
	 * The dispatcher of a recorded run: [planner] (already counted by the lock-step), handing over to [pipeline], its
	 * decisions credited to [plannerAuthor].
	 */
	private fun recordingDriver(
		loop: ShuntingLoop,
		pipeline: RoutedPipeline,
		oldQueue: DirectDecisionHandOff,
		planner: DispatcherPlanner,
		perception: DefaultNetworkPerceptionPort,
		signal: DefaultSnapshotSignal,
		plannerAuthor: ActionAuthor
	): AgentLoopDriver =
		AgentLoopDriver(
			perceptionPort = perception,
			planner = planner,
			commandQueue = oldQueue,
			controller = NoOpSimulationController,
			dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(loop::getLatestObservation),
			snapshotSignal = signal,
			isSimActive = loop::isSimActive,
			cycleHandOff = pipeline.handOff,
			plannerAuthor = plannerAuthor
		)

	/** The control step of a recorded run: publish the tick to [lockStep], drain, then release one dispatcher cycle. */
	private fun wireRecordingSteps(
		loop: ShuntingLoop,
		perception: DefaultNetworkPerceptionPort,
		lockStep: RoutedLockStep,
		applier: DispatchDecisionApplier,
		signal: DefaultSnapshotSignal,
		queueGauge: DispatcherQueueGauge?
	) {
		loop.snapshotCaptureHook = perception::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				lockStep.publish(loop.getLatestObservation().tick)
				// Issue #1624: the production sample, around the drain.
				sampled(queueGauge, loop) { applier.onControlStep() }
				lockStep.step(signal)
			}
	}

	/** The driver thread of a recorded run; [runtime] brackets it with one routing run. */
	private fun recordingDriverAction(
		runtime: DispatcherRuntime,
		driver: AgentLoopDriver,
		lockStep: RoutedLockStep
	): suspend () -> Unit =
		{
			while (runtime.isActive) {
				if (driver.runCycle()) lockStep.cycleDone()
			}
		}

	/**
	 * Runs the recorded run to its end, then releases [lockStep] (a batch held for a later tick is let go) before the
	 * recording, frozen at the run end, is read; with [recorder] the stream is recorded into it.
	 */
	private fun finishRecording(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		capture: CommandStreamCapture,
		lockStep: RoutedLockStep,
		recorder: DispatcherRunRecorder?,
		runtime: DispatcherRuntime,
		runRecordSink: (RunRecord) -> Unit
	): CommandStreamRecording {
		context.setMainProcess(loop)
		runWithDispatcher(runtime) { context.run() }
		lockStep.end()
		val record = context.getMetricsServices().getMetricsCollectionService().runRecord()
		record?.let(runRecordSink)
		// Issue #1572 review: one captured-run read for all three figures - two volatile reads of `latest`
		// could mix two runs.
		val run = capture.latestRun()
		val refusedAtTranslation = run?.refusedAtTranslation.orEmpty()
		return capture.recording(record).also {
			recorder?.recordCommandStream(it, run?.undrainedCycles ?: 0L, refusedAtTranslation)
		}
	}

	/** The control step of a replay: the recorded batches of the tick are posted, then the drain takes them. */
	private fun wireReplaySteps(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		feeder: RoutedReplayFeeder,
		applier: DispatchDecisionApplier,
		queueGauge: DispatcherQueueGauge?
	) {
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				feeder.feed(loop.latestDispatchLoopSnapshot())
				// Issue #1624 (ruling D6): after the feeder and around the drain, as in production.
				sampled(queueGauge, loop) { applier.onControlStep() }
			}
	}

	/** The step's [drain], sampled by [queueGauge] around it when one is given (Issue #1624). */
	private fun sampled(
		queueGauge: DispatcherQueueGauge?,
		loop: ShuntingLoop,
		drain: () -> Unit
	) {
		if (queueGauge == null) drain() else queueGauge.sample(loop.latestDispatchLoopSnapshot().tick, drain)
	}

	private fun applier(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		oldQueue: DirectDecisionHandOff,
		pipeline: RoutedPipeline,
		routeTable: RouteTable,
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
			routeTable = routeTable,
			routed = pipeline
		)

	companion object {
		/** The rule-based planner of a recorded run on [loop]'s station capacity. */
		fun ruleBasedPlanner(loop: ShuntingLoop): DispatcherPlanner =
			RuleBasedPlanAdapter(RuleBasedDispatcher(loop.stationCapacity))

		/** The end time of a run, in simulated seconds. */
		const val END_TIME: Long = 120L
	}
}
