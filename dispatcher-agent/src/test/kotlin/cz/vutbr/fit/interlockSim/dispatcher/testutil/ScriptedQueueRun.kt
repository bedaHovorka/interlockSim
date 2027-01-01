/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.testutil

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.RegistryPartialRouteReleaser
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayProgress
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.countedAutomaticsFrom
import cz.vutbr.fit.interlockSim.dispatcher.planner.progress
import cz.vutbr.fit.interlockSim.dispatcher.planner.toRailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.toRunEndCause
import cz.vutbr.fit.interlockSim.exceptions.DispatcherIdleException
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.PlannedArrivals
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.armCommandExecution
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedRailwayOutcome
import cz.vutbr.fit.interlockSim.testutil.scriptedRailwayOutcome
import java.util.Collections
import java.util.IdentityHashMap

/**
 * What [runScriptedThroughQueue] returns: the loop, the frozen run snapshot, the railway outcome, the
 * number of control ticks the planner was called on, the simulated time the run ended at and the run's
 * orphan-reservation sweeper (Issue #1584), whose counters the SP6 proof reads, and [sweeperReleaseCalls], the
 * `releaseRouteDetailed` calls that sweeper made (the spy of ruling R38: the proof asserts it never called).
 */
class ScriptedQueueRun(
	val loop: ShuntingLoop,
	val snapshot: DispatcherRunSnapshot,
	val railwayOutcome: ScriptedRailwayOutcome,
	val controlTicks: Long,
	val runEndTime: Double?,
	val sweeper: OrphanReservationSweeper?,
	val sweeperReleaseCalls: Int = 0
)

/**
 * The small adapter of Issue #1479 that feeds a [ScriptedPlanner] into the agent stack's applier,
 * runs `shuntingLoop` on [context] until [endTime] and records the run. It lives in the test sources
 * of `:dispatcher-agent` because `:core-test` must not depend on this module. The planner writes
 * [HighLevelCommand]s, and since #1480 they go to the translator directly
 * ([DispatchDecisionApplier.applyCommands]): no `ActuatorCommandQueue`, no high-level hand-off, then the
 * low-level queue and its drain.
 *
 * Inline, as ADR part 1 §3.4 of #1474 rules for CI twins: in each control step, on the simulation
 * thread, after the tick's observation is published, it calls the planner once with that
 * observation and carries its commands out through the translator, the low-level queue and the drain
 * in the same step (O = N = D). There is no driver thread and no wait.
 *
 * Recording, so the run is judged like an LLM run (ruling Q2 of #1474):
 * - every command is handed in with author [ActionAuthor.LLM], explicitly, so the applier never falls
 *   back to a default author and an applied command is never unattributed; a script that returns one
 *   command reference twice in a tick still fails the run ([requireDistinctCommandReferences]), the rule
 *   of #1479 for scripts;
 * - each control step is one tick ([scriptedTickOutcome]): [TickOutcome.LLM_ACTIONS] when the
 *   planner wrote at least one command other than `NoOp`, [TickOutcome.LLM_NO_OP] when it wrote
 *   nothing or only `NoOp` (a scripted silence is an explicit decision to do nothing, counted
 *   under the `NO_OP` silent-cycle cause). The two are not distinct yet: an empty list and a
 *   `NoOp`-only list both record as `LLM_NO_OP` today, and `NO_TOOL_CALL` and `PARSE_ERROR` (the
 *   halves of the former `EMPTY_PLAN`, Issue #1635) are fed only by LLM replies and the `LLM_SILENT_*`
 *   outcomes, never by a scripted tick. The `NO_OP`/`NO_TOOL_CALL` split is owned by #1480, when the
 *   translator wires the planner to the low-level queue;
 * - the run-level command source is [CommandSourceKind.SCRIPTED] with the script name;
 * - the run end ([finishScriptedRun]) mirrors production: the measured railway outcome and the
 *   counted automatics are recorded before the snapshot freezes, and the end cause follows the run
 *   record's classification with the #930 starvation adjustment (a natural completion in which no
 *   train exited is STARVED);
 * - the twin wires the `OrphanReservationSweeper` the LLM arm wires (Issue #1584), in the production order: it
 *   sweeps after the applier's control step, inside the idle-work step, so the sweeper rows C4-C6 can act and
 *   are read at the run end like production's. [wireSweeper] `false` leaves it out, for a test that isolates a
 *   kernel automatic the sweeper would otherwise act on first;
 * - a [ScriptedStepObserver] sees the step's phases (start, every commit, apply end, sweep, end), so the SP6 proof
 *   can tell which command or sweep a state change belongs to (Issue #1584, PR 2);
 * - the stall deferral is armed, as in every production wiring with a dispatcher (Issue #1976);
 * - the run watchdog's idle-work trigger is armed around the step (Issue #1485, ruling R8: the CI twin of
 *   an LLM run arms it), with [idleBoundSimSeconds] as its bound; a run it ends is recorded as
 *   [RunEndCause.DISPATCHER_IDLE].
 */
fun runScriptedThroughQueue(
	context: DefaultSimulationContext,
	planner: ScriptedPlanner,
	endTime: Long,
	idleBoundSimSeconds: Double = DispatcherRunConfig.DEFAULT_IDLE_BOUND_SIM_SECONDS,
	commitObserver: (CommandCommit) -> Unit = {},
	wireSweeper: Boolean = true,
	stepObserver: ScriptedStepObserver = ScriptedStepObserver.NONE
): ScriptedQueueRun =
	wireScriptedThroughQueue(
		context,
		planner,
		endTime,
		idleBoundSimSeconds,
		commitObserver = commitObserver,
		wireSweeper = wireSweeper,
		stepObserver = stepObserver
	).run()

/**
 * The wiring half of [runScriptedThroughQueue]: builds the loop, the applier, the recorder and the idle-work
 * step on [context] once. A [watchdog] passed in is shared with an earlier wiring, so a test can run a second
 * fresh loop around the clock of the first (Issue #1485). [plannedArrivals] and [maxConcurrentTrains] go to the loop
 * as they are (Issue #1976: a run with exactly the trains it needs); the defaults give the seeded random trains.
 */
fun wireScriptedThroughQueue(
	context: DefaultSimulationContext,
	planner: ScriptedPlanner,
	endTime: Long,
	idleBoundSimSeconds: Double = DispatcherRunConfig.DEFAULT_IDLE_BOUND_SIM_SECONDS,
	watchdog: IdleWorkWatchdog =
		IdleWorkWatchdog(IdleWorkWatchdog.boundFor(idleBoundSimSeconds, longestPlannedDwellSeconds = 0.0)),
	commitObserver: (CommandCommit) -> Unit = {},
	wireSweeper: Boolean = true,
	stepObserver: ScriptedStepObserver = ScriptedStepObserver.NONE,
	plannedArrivals: PlannedArrivals? = null,
	maxConcurrentTrains: Int? = null
): ScriptedWiring {
	context.getInOuts()
	val loop =
		ShuntingLoop(context, endTime, maxConcurrentTrains = maxConcurrentTrains, plannedArrivals = plannedArrivals)
	loop.installStallDeferral()
	val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
	val recorder = scriptedRecorder(planner)
	val actuator = DefaultNetworkActuatorPort(env = context)
	// Issue #1588 (R44): the scripted twin of the LLM arm reads the table the LLM arm reads, built here at wiring.
	val applier =
		scriptedApplier(
			context,
			loop,
			actuator,
			buildRouteTable(context),
			IdleWorkWatchdogStep.commandSink(watchdog, recorder::onActionOutcome),
			{ commit ->
				stepObserver.onCommit(commit)
				commitObserver(commit)
			}
		)
	val sweeperActuator = ReleaseCountingActuator(actuator)
	val sweeper = if (wireSweeper) scriptedSweeper(context, loop, perception, sweeperActuator) else null
	val step = ScriptedControlStep(planner, loop, recorder, applier, sweeper, stepObserver)
	loop.snapshotCaptureHook = perception::captureSnapshot
	loop.controlStepListener = IdleWorkWatchdogStep(step, loop::hasActionableWork, context, watchdog)
	context.setMainProcess(loop)
	return ScriptedWiring(context, loop, recorder, step, watchdog, sweeper, sweeperActuator)
}

/**
 * The phases of one scripted control step (Issue #1584, PR 2), all on the simulation thread: [onStepStart] before
 * the planner, [onCommit] right after each drained command is carried out, [onApplyEnd] after the drain,
 * [onSweepStart] and [onSweepEnd] around the sweeper (only when one is wired) and [onStepEnd] last. The SP6 proof's
 * record of the excluded automatics reads them to tie each state change to the command or sweep it belongs to.
 */
interface ScriptedStepObserver {
	fun onStepStart(tick: Long) {}

	fun onCommit(commit: CommandCommit) {}

	fun onApplyEnd() {}

	fun onSweepStart() {}

	fun onSweepEnd() {}

	fun onStepEnd(tick: Long) {}

	companion object {
		/** Observes nothing. */
		val NONE: ScriptedStepObserver = object : ScriptedStepObserver {}
	}
}

/**
 * The sweeper's actuator in the twin: [delegate], with its `releaseRouteDetailed` calls counted (the spy of ruling
 * R38, Issue #1584: the proof asserts that the sweeper never called it).
 */
internal class ReleaseCountingActuator(
	private val delegate: NetworkActuatorPort
) : NetworkActuatorPort by delegate {
	var releaseCalls: Int = 0
		private set

	override fun releaseRouteDetailed(trainName: String): RouteRelease {
		releaseCalls++
		return delegate.releaseRouteDetailed(trainName)
	}
}

/**
 * The orphan-reservation sweeper of the scripted twin (Issue #1584), built like the LLM arm's
 * (`ExampleRegistry.orphanSweeperOf`): the twin's perception port, the loop's observation as its queue
 * source, the actuator the applier uses, the registry-backed partial releaser and the context's expiry clocks.
 */
private fun scriptedSweeper(
	context: DefaultSimulationContext,
	loop: ShuntingLoop,
	perception: NetworkPerceptionPort,
	actuator: NetworkActuatorPort
): OrphanReservationSweeper =
	OrphanReservationSweeper(
		perceptionPort = perception,
		dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(loop::getLatestObservation),
		actuatorPort = actuator,
		partialReleaser =
			RegistryPartialRouteReleaser(
				registry = context.scope.get<PathReservationRegistry>(),
				pathReservationService = context.getRoutingServices().getPathReservationService()
			),
		expiryClocks = context.getRoutingServices().getExpiryClocks()
	)

/** A wired scripted run: [run] runs the context once and records the outcome. */
class ScriptedWiring internal constructor(
	private val context: DefaultSimulationContext,
	val loop: ShuntingLoop,
	private val recorder: DispatcherRunRecorder,
	private val step: ScriptedControlStep,
	val watchdog: IdleWorkWatchdog,
	val sweeper: OrphanReservationSweeper?,
	private val sweeperActuator: ReleaseCountingActuator
) {
	/** Runs the context once; a run the idle-work watchdog ends is recorded as [RunEndCause.DISPATCHER_IDLE]. */
	fun run(): ScriptedQueueRun {
		val idle =
			try {
				context.run()
				false
			} catch (_: DispatcherIdleException) {
				true
			}
		val record =
			checkNotNull(context.getMetricsServices().getMetricsCollectionService().runRecord()) {
				"The scripted run ended without a run record"
			}
		return ScriptedQueueRun(
			loop = loop,
			snapshot = recorder.finishScriptedRun(record, idle, sweeper),
			railwayOutcome = context.scriptedRailwayOutcome(),
			controlTicks = step.controlTicks,
			runEndTime = context.lastRunEndTime,
			sweeper = sweeper,
			sweeperReleaseCalls = sweeperActuator.releaseCalls
		)
	}
}

/** The run recorder of a scripted run: an LLM arm, with the command source scripted under the script name. */
private fun scriptedRecorder(planner: ScriptedPlanner): DefaultDispatcherRunRecorder =
	DefaultDispatcherRunRecorder(
		runId = "scripted-${planner.name}",
		arm = DispatcherArm.LLM_TOOL_CALLING,
		params = scriptedRunParameters(planner)
	).also { it.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, planner.name)) }

/**
 * The applier on [loop], reporting to [actionOutcomeSink]; its translator and hold port read [routeTable]. Its own
 * `DirectDecisionHandOff` stays empty: the
 * script's commands are handed in through [DispatchDecisionApplier.applyCommands]. Its executor and hold port come
 * from the shared factory [armCommandExecution] (Issue #1582), as every other arm's: the hold port is the loop's
 * hold evaluator and a produced `SetSwitch` is checked against the live switch reading.
 */
private fun scriptedApplier(
	context: DefaultSimulationContext,
	loop: ShuntingLoop,
	actuator: NetworkActuatorPort,
	routeTable: RouteTable,
	actionOutcomeSink: ActionOutcomeSink,
	commitObserver: (CommandCommit) -> Unit
): DispatchDecisionApplier {
	val execution =
		loop.armCommandExecution(
			env = context,
			routeTable = routeTable,
			actuator = actuator,
			// Issue #1580: the twin's step is the idle-work step, which bounds a hold; no hold clock beside it.
			idleWatchdogStepArmed = true
		)
	return DispatchDecisionApplier(
		queue = DirectDecisionHandOff(),
		networkActuator = actuator,
		onApproveTrain = loop::approveQueuedTrain,
		commandExecution = execution,
		activeTrainCountProvider = { loop.getApprovedTrains().size },
		onApplyTimeCapacityRefusal = loop::recordCapacityRefusedEntry,
		maxConcurrentTrains = loop.stationCapacity,
		onBlockTransition = loop::incrementBlockTransition,
		onFailedReservation = loop::incrementFailedReservation,
		actionOutcomeSink = actionOutcomeSink,
		snapshotSource = loop::latestDispatchLoopSnapshot,
		commitObserver = commitObserver,
		routeTable = routeTable
	)
}

/**
 * One control step of a scripted run, on the simulation thread: calls [planner] once with the tick's
 * observation, records the tick, and hands its commands with author `LLM` to [applier], which translates,
 * posts and drains them in the same step (O = N = D). Then [sweeper] sweeps, after the applier, as in
 * production: a route requested this tick is not judged stale before it has had a single tick (Issue #1584).
 */
internal class ScriptedControlStep(
	private val planner: ScriptedPlanner,
	private val loop: ShuntingLoop,
	private val recorder: DispatcherRunRecorder,
	private val applier: DispatchDecisionApplier,
	private val sweeper: OrphanReservationSweeper? = null,
	private val observer: ScriptedStepObserver = ScriptedStepObserver.NONE
) : ControlStepListener {
	/** The control ticks the planner was called on. */
	var controlTicks: Long = 0L
		private set

	override fun onControlStep() {
		val observation = loop.latestDispatchLoopSnapshot()
		observer.onStepStart(observation.tick)
		val commands = planner.commandsAt(observation)
		requireDistinctCommandReferences(commands, planner.name, observation.tick)
		recorder.onTick(TickRecord(scriptedTickOutcome(commands), simTime = observation.snapshot.simTime))
		controlTicks++
		// The tick index the queue's correlation cycle gave before #1480: one cycle per control step.
		applier.applyCommands(commands, ActionAuthor.LLM, "script ${planner.name}", tickIndex = controlTicks)
		observer.onApplyEnd()
		sweeper?.let {
			observer.onSweepStart()
			it.sweep()
			observer.onSweepEnd()
		}
		observer.onStepEnd(observation.tick)
	}
}

/**
 * The tick outcome the adapter records for the [commands] of one control step:
 * [TickOutcome.LLM_ACTIONS] when at least one of them is not a [HighLevelCommand.NoOp], and
 * [TickOutcome.LLM_NO_OP] when there is none or only `NoOp`. A `NoOp` becomes today's `NoAction`, which
 * the applier applies and records nothing for, so a tick of only `NoOp` is the explicit no_op of ADR
 * part 1b.1.
 */
internal fun scriptedTickOutcome(commands: List<HighLevelCommand>): TickOutcome =
	if (commands.any { it !is HighLevelCommand.NoOp }) TickOutcome.LLM_ACTIONS else TickOutcome.LLM_NO_OP

/**
 * Fails the run when [commands] hold one command reference more than once ([HighLevelCommand.NoOp]
 * exempt). The rule of #1479 for scripts stays although the commands no longer pass the queue: a script
 * that ran through the old `ActuatorCommandQueue`, whose [CommandCorrelationMap] keyed commands by reference, would
 * lose the author of a repeated reference, so a script returns a new instance for each command. A `NoOp`
 * is never recorded as an action.
 */
internal fun requireDistinctCommandReferences(
	commands: List<HighLevelCommand>,
	scriptName: String,
	tick: Long
) {
	val seen: MutableSet<HighLevelCommand> = Collections.newSetFromMap(IdentityHashMap())
	val repeated = commands.filter { it !is HighLevelCommand.NoOp && !seen.add(it) }
	check(repeated.isEmpty()) {
		"Script '$scriptName' returned the same ${repeated.first()::class.simpleName} instance more than once at " +
			"tick $tick: the command queue correlates commands by reference, so the repeat would be applied " +
			"without an author. Return a new instance for each command."
	}
}

/**
 * Finishes a scripted run from its run [record] the way the production run end does
 * (`DispatcherRunSummaries.finishAndPersist` in `:desktop-ui`): it records the measured railway
 * outcome and the counted automatics without an action path BEFORE [DispatcherRunRecorder.finish]
 * freezes the snapshot, so an expiry the script lets happen is counted under `EXPIRY` (ADR part 1b.1).
 *
 * The end cause follows the record's run-end classification, adjusted like
 * `DispatcherRunSummaries.starvationAdjusted` (Issue #930), which `:dispatcher-agent` cannot reach:
 * a natural completion in which the railway achieved nothing ([RailwayProgress.STARVED], no train
 * exited) is recorded as [RunEndCause.STARVED].
 *
 * The sweeper rows C4-C6 are read from [sweeper], the run's `OrphanReservationSweeper` (Issue #1584); without
 * one they stay 0 and are present (the recorder writes every row).
 *
 * A run the idle-work watchdog ended ([endedIdle], Issue #1485) is recorded as [RunEndCause.DISPATCHER_IDLE],
 * whatever its classification.
 */
internal fun DispatcherRunRecorder.finishScriptedRun(
	record: RunRecord,
	endedIdle: Boolean = false,
	sweeper: OrphanReservationSweeper? = null
): DispatcherRunSnapshot {
	val outcome = record.toRailwayOutcome()
	recordRailwayOutcome(outcome)
	onCountedAutomatics(countedAutomaticsFrom(record, sweeper))
	if (endedIdle) return finish(RunEndCause.DISPATCHER_IDLE)
	val cause = record.classification.toRunEndCause()
	val starved = cause == RunEndCause.NATURAL_COMPLETION && outcome.progress() == RailwayProgress.STARVED
	return finish(if (starved) RunEndCause.STARVED else cause)
}

/** Run parameters of a scripted run: no model, so the model field names the script. */
private fun scriptedRunParameters(planner: ScriptedPlanner): RunParameters =
	RunParameters(
		tickPeriodMs = 0L,
		historyN = 0,
		temperature = 0.0,
		maxActionsPerTick = Int.MAX_VALUE,
		model = "scripted:${planner.name}",
		seed = null
	)
