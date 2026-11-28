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

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.agents.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.toRunEndCause
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedRailwayOutcome
import cz.vutbr.fit.interlockSim.testutil.scriptedRailwayOutcome
import java.util.Collections
import java.util.IdentityHashMap

/**
 * What [runScriptedThroughQueue] returns: the loop, the frozen run snapshot, the railway outcome and
 * the number of control ticks the planner was called on.
 */
class ScriptedQueueRun(
	val loop: ShuntingLoop,
	val snapshot: DispatcherRunSnapshot,
	val railwayOutcome: ScriptedRailwayOutcome,
	val controlTicks: Long
)

/**
 * The small adapter of Issue #1479 that feeds a [ScriptedPlanner] into today's [ActuatorCommandQueue],
 * runs `shuntingLoop` on [context] until [endTime] and records the run. It lives in the test sources
 * of `:dispatcher-agent` because `:core-test` must not depend on this module; #1478 re-points it to
 * the high-level queue.
 *
 * Inline, as ADR part 1 §3.4 of #1474 rules for CI twins: in each control step, on the simulation
 * thread, after the tick's observation is published, it calls the planner once with that
 * observation, posts the commands to the queue and drains them through [DispatchDecisionApplier] in
 * the same step (O = N = D). There is no driver thread and no wait.
 *
 * Recording, so the run is judged like an LLM run (ruling Q2 of #1474):
 * - every command is posted with author [ActionAuthor.LLM], explicitly, and registered in a
 *   [CommandCorrelationMap], so the applier never falls back to a default author and an applied
 *   command is never unattributed; a script that returns one command reference twice in a tick
 *   fails the run ([requireDistinctCommandReferences]), since the map keys commands by reference;
 * - each control step is one tick ([scriptedTickOutcome]): [TickOutcome.LLM_ACTIONS] when the
 *   planner wrote at least one command other than `NoAction`, [TickOutcome.LLM_NO_OP] when it wrote
 *   nothing or only `NoAction` (a scripted silence is an explicit decision to do nothing, counted
 *   under the `NO_OP` silent-cycle cause). After #1478 the two become distinct:
 *   an explicit `NoOp` command maps to `NO_OP` and an empty list maps to `EMPTY_PLAN`;
 * - the run-level command source is [CommandSourceKind.SCRIPTED] with the script name;
 * - the end cause follows the run-end classification of the context.
 */
fun runScriptedThroughQueue(
	context: DefaultSimulationContext,
	planner: ScriptedPlanner,
	endTime: Long
): ScriptedQueueRun {
	context.getInOuts()
	val loop = ShuntingLoop(context, endTime)
	val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
	val correlationMap = CommandCorrelationMap()
	val queue = ActuatorCommandQueue(correlationMap = correlationMap)
	val recorder =
		DefaultDispatcherRunRecorder(
			runId = "scripted-${planner.name}",
			arm = DispatcherArm.LLM_TOOL_CALLING,
			params = scriptedRunParameters(planner)
		)
	recorder.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, planner.name))
	val applier =
		DispatchDecisionApplier(
			queue = queue,
			networkActuator = DefaultNetworkActuatorPort(env = context),
			onApproveTrain = loop::approveQueuedTrain,
			activeTrainCountProvider = { loop.getApprovedTrains().size },
			maxConcurrentTrains = loop.stationCapacity,
			onBlockTransition = loop::incrementBlockTransition,
			onFailedReservation = loop::incrementFailedReservation,
			correlationMap = correlationMap,
			actionOutcomeSink = recorder::onActionOutcome
		)
	var controlTicks = 0L
	loop.snapshotCaptureHook = perception::captureSnapshot
	loop.controlStepListener =
		ControlStepListener {
			val observation = loop.latestDispatchLoopSnapshot()
			queue.advanceCorrelationCycle()
			val commands = planner.commandsAt(observation)
			requireDistinctCommandReferences(commands, planner.name, observation.tick)
			check(queue.postAll(commands, ActionAuthor.LLM, "script ${planner.name}")) {
				"The command queue refused the scripted commands of tick ${observation.tick}"
			}
			recorder.onTick(TickRecord(scriptedTickOutcome(commands), simTime = observation.snapshot.simTime))
			controlTicks++
			applier.onControlStep()
		}
	context.setMainProcess(loop)
	context.run()

	val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
	val cause = checkNotNull(summary.classification) { "The run ended without a run-end classification" }
	return ScriptedQueueRun(
		loop = loop,
		snapshot = recorder.finish(cause.toRunEndCause()),
		railwayOutcome = context.scriptedRailwayOutcome(),
		controlTicks = controlTicks
	)
}

/**
 * The tick outcome the adapter records for the [commands] of one control step:
 * [TickOutcome.LLM_ACTIONS] when at least one of them is not [DispatchDecision.NoAction], and
 * [TickOutcome.LLM_NO_OP] when there is none or only `NoAction`. The applier applies and records
 * nothing for a `NoAction`, so a tick of only `NoAction` is the explicit no_op of ADR part 1b.1.
 */
internal fun scriptedTickOutcome(commands: List<DispatchDecision>): TickOutcome =
	if (commands.any { it !is DispatchDecision.NoAction }) TickOutcome.LLM_ACTIONS else TickOutcome.LLM_NO_OP

/**
 * Fails the run when [commands] hold one command reference more than once ([DispatchDecision.NoAction]
 * exempt). [CommandCorrelationMap] keys commands by reference and drops an entry when the command is
 * applied, so the repeat would be applied without an author and counted as unattributed although
 * the script posted it as `LLM`. `NoAction` is a single object and is never recorded as an action.
 */
internal fun requireDistinctCommandReferences(
	commands: List<DispatchDecision>,
	scriptName: String,
	tick: Long
) {
	val seen: MutableSet<DispatchDecision> = Collections.newSetFromMap(IdentityHashMap())
	val repeated = commands.filter { it !is DispatchDecision.NoAction && !seen.add(it) }
	check(repeated.isEmpty()) {
		"Script '$scriptName' returned the same ${repeated.first()::class.simpleName} instance more than once at " +
			"tick $tick: the command queue correlates commands by reference, so the repeat would be applied " +
			"without an author. Return a new instance for each command."
	}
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
