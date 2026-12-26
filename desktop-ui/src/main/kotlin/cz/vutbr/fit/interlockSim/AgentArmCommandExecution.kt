/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.EmergencyPoster
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop

/**
 * The command executor and the hold port of the agent stack on [loop] (Issues #1483, #1582), for the
 * `DispatchDecisionApplier` that `ExampleRegistry.wireDispatcherAgent` builds: from the shared factory
 * [armCommandExecution], on [actuatorPort], with the hold port installed as the loop's hold evaluator and the
 * switch reading of [context]. No arm holds a train yet, so the hold table stays empty and the evaluation is a
 * no-op.
 *
 * One idle clock per run (Issue #1580): [idleWatchdogStepArmed] is whether `wireDispatcherAgent` wraps the loop's
 * control step in the idle-work step (the LLM arm and its replay); the planner-less arms (console and GUI) do not,
 * so their hold port gets the hold clock.
 *
 * [routeTable] is the arm's table ([armRouteTableOf], Issue #1588): the table built at wiring on the LLM arm and its
 * replay, [RouteTable.EMPTY] on the planner-less arm, where a give-way hold is refused at D unless its point is the
 * end of one of X's live routes or lies between two blocks of one
 * ([forTrainWillPass][cz.vutbr.fit.interlockSim.ports.forTrainWillPass]).
 */
internal fun agentArmCommandExecution(
	context: SimulationContext,
	loop: ShuntingLoop,
	actuatorPort: NetworkActuatorPort,
	routeTable: RouteTable,
	idleWatchdogStepArmed: Boolean
): ArmCommandExecution =
	armCommandExecution(
		env = context,
		routeTable = routeTable,
		actuator = actuatorPort,
		loop =
			ArmLoopHooks(
				admitTrain = loop::approveQueuedTrain,
				approvedTrains = loop::getApprovedTrains,
				snapshotSource = loop::latestDispatchLoopSnapshot,
				installHoldEvaluator = { loop.holdEvaluator = it }
			),
		idleWatchdogStepArmed = idleWatchdogStepArmed
	)

/**
 * [agentArmCommandExecution], published into [context]'s scope (Issue #1639), so that the V2 tools and the LLM
 * planner, built before the applier, reach the same emergency queue ([armEmergencyQueue]). Call once per context, on
 * the wiring thread, before `run()`.
 */
internal fun publishedAgentArmCommandExecution(
	context: DefaultSimulationContext,
	loop: ShuntingLoop,
	actuatorPort: NetworkActuatorPort,
	routeTable: RouteTable,
	idleWatchdogStepArmed: Boolean
): ArmCommandExecution =
	agentArmCommandExecution(context, loop, actuatorPort, routeTable, idleWatchdogStepArmed)
		.also { context.scope.publish(it) }

/** The emergency queue of [context]'s published agent-arm execution, or `null` before it is built. */
internal fun armEmergencyQueue(context: DefaultSimulationContext): EmergencyCommandQueue? =
	context.scope.publishedOrNull<ArmCommandExecution>()?.emergencyQueue

/**
 * The V2 tools' inputs of the routed LLM arm (Issues #1588, #1639): the arm's [routeTable], [loop]'s published
 * snapshot, and the way onto the arm's emergency channel, read when a tool posts (the applier that owns the queue is
 * built after this), through the mode gate of [context]'s dispatcher mode.
 */
internal fun v2ToolInputsOf(
	context: DefaultSimulationContext,
	loop: ShuntingLoop,
	routeTable: RouteTable
): V2ToolInputs =
	V2ToolInputs(routeTable, loop::latestDispatchLoopSnapshot) {
		armEmergencyQueue(context)?.let { EmergencyPoster(it, context.scope.getOrNull<DispatcherModeState>()) }
	}
