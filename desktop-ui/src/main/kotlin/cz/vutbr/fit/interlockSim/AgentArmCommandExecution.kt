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
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop

/**
 * The command executor and the hold port of the agent stack on [loop] (Issues #1483, #1582), for the
 * `DispatchDecisionApplier` that `ExampleRegistry.wireDispatcherAgent` builds: from the shared factory
 * [armCommandExecution], on [actuatorPort], with the hold port installed as the loop's hold evaluator and the
 * switch reading of [context]. No arm holds a train yet, so the hold table stays empty and the evaluation is a
 * no-op.
 *
 * Open point: the hold port gets `RouteTable.EMPTY` until the hold producer (SP9 (b), #1484) supplies a table;
 * until then a give-way hold is refused at D unless its point is the end of one of X's live routes or lies
 * between two blocks of one ([forTrainWillPass][cz.vutbr.fit.interlockSim.ports.forTrainWillPass]).
 */
internal fun agentArmCommandExecution(
	context: SimulationContext,
	loop: ShuntingLoop,
	actuatorPort: NetworkActuatorPort
): ArmCommandExecution =
	armCommandExecution(
		env = context,
		routeTable = RouteTable.EMPTY,
		actuator = actuatorPort,
		admitTrain = loop::approveQueuedTrain,
		approvedTrains = loop::getApprovedTrains,
		snapshotSource = loop::latestDispatchLoopSnapshot,
		installHoldEvaluator = { loop.holdEvaluator = it }
	)
