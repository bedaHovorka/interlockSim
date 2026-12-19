/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.EnvEmergencyWorld
import cz.vutbr.fit.interlockSim.ports.EnvHoldWorld
import cz.vutbr.fit.interlockSim.ports.LiveDrainState
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.Train
import cz.vutbr.fit.interlockSim.sim.TrainHoldEvaluator
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The command executor of one arm with its hold port, built together by [armCommandExecution] (Issue #1582).
 *
 * @property executor the arm's [NetworkCommandExecutor]: it holds through [holdPort] and refuses a `SetSwitch`
 *   on the live switch conditions of the context
 * @property holdPort the arm's [DefaultTrainLifecyclePort], already installed as the loop's hold evaluator
 * @property emergencyQueue the arm's emergency queue (Issue #1484): a restricting command posted here is carried
 *   out at the next drain of [emergencyChannel], first
 * @property emergencyChannel the queue with its executor ([executor]), for the arm's [LowLevelDrain]
 */
class ArmCommandExecution internal constructor(
	val executor: NetworkCommandExecutor,
	val holdPort: DefaultTrainLifecyclePort,
	val emergencyQueue: EmergencyCommandQueue
) {
	val emergencyChannel: EmergencyChannel = EmergencyChannel(emergencyQueue, executor)
}

/**
 * The loop callbacks one arm's command execution is built on ([armCommandExecution]); on a `ShuntingLoop` they are
 * its own members. Grouped in one value (Issue #1580) so the factory keeps a short parameter list.
 *
 * @property admitTrain admits a queued train (`ShuntingLoop.approveQueuedTrain`)
 * @property approvedTrains the loop's active trains (`ShuntingLoop.getApprovedTrains`)
 * @property snapshotSource the loop's published snapshot (`ShuntingLoop.latestDispatchLoopSnapshot`)
 * @property installHoldEvaluator makes the hold port the loop's hold evaluator (`loop.holdEvaluator = it`)
 */
class ArmLoopHooks(
	val admitTrain: (String) -> Unit,
	val approvedTrains: () -> List<Train>,
	val snapshotSource: () -> DispatchLoopSnapshot,
	val installHoldEvaluator: (TrainHoldEvaluator) -> Unit
)

/**
 * Builds the [NetworkCommandExecutor] and the hold port ([DefaultTrainLifecyclePort]) of one arm, the one place
 * every arm wiring gets them from (Issue #1582). Before it the two were assembled by hand at each wiring, and one
 * copy had drifted: the scripted twin and the lagged seam had no hold port (PR #1568).
 *
 * What every arm gets:
 * - the hold port on [actuator], reading [routeTable] for the far-side rule and, for the live state at D, the
 *   drain state ([LiveDrainState], Issue #1581): the [loop]'s snapshot source with its railway captured live, so
 *   a route freed or set or a train admitted earlier in the same drain counts; its hold table is per run of [env];
 * - the hold port installed as the loop's hold evaluator through the [loop]'s hook, so the loop evaluates it at
 *   every control step;
 * - the executor on the same [actuator], admitting through the [loop], holding through that port, and with the
 *   fail-closed switch reader [EnvironmentSwitchConditions] of [env]: a `SetSwitch` is refused unless the switch
 *   is free;
 * - the bound of a hold (Issue #1580): a run has one idle clock. Unless [idleWatchdogStepArmed] says that the
 *   arm wraps its control step in the #1485 idle-work step (which then bounds the run, clause (c) of
 *   `ShuntingLoop.hasActionableWork` counting a held train with no route), the hold port gets a hold clock
 *   ([DefaultTrainLifecyclePort.holdClock], an [IdleWorkWatchdog] with
 *   [IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS]): a hold table that stays non-empty for longer than the bound
 *   ends the run with `DISPATCHER_IDLE`;
 * - the emergency channel (Issue #1484): an [EmergencyCommandQueue] stamping P from the [loop]'s snapshot tick, and the
 *   executor's emergency path over the live railway ([EnvEmergencyWorld]); the STOP latches of the channel are
 *   cleared at every run end of [env].
 *
 * It takes function references, not a `ShuntingLoop`, so a wiring that holds only the loop's callbacks (the
 * agent stack's `DispatchDecisionApplier` wiring) builds it the same way. On a `ShuntingLoop`:
 * ```kotlin
 * armCommandExecution(
 *     env, routeTable, actuator,
 *     ArmLoopHooks(
 *         admitTrain = loop::approveQueuedTrain,
 *         approvedTrains = loop::getApprovedTrains,
 *         snapshotSource = loop::latestDispatchLoopSnapshot,
 *         installHoldEvaluator = { loop.holdEvaluator = it }
 *     ),
 *     idleWatchdogStepArmed = false
 * )
 * ```
 *
 * Simulation thread only, like the executor and the port it builds; call it at wiring, before the first run.
 *
 * @param env the simulation context: the hold port's environment and run-end hook, and the switch reading
 * @param routeTable the #1471 route table the hold port and the V2 translations read (`buildRouteTable` at
 *   wiring, Issue #1588; the rule-based arms pass the empty table, R44)
 * @param actuator the network actuator the executor and the hold port share
 * @param loop the loop callbacks: admission, the active trains, the published snapshot and the hold-evaluator hook
 * @param idleWatchdogStepArmed whether the arm wraps its control step in the idle-work step
 *   (`IdleWorkWatchdogStep`: the LLM arm, its replay and the scripted twin); `false` (the default, so an arm
 *   that says nothing is bounded) gives the hold port its hold clock. Every arm wiring passes it explicitly.
 */
fun armCommandExecution(
	env: SimulationContext,
	routeTable: RouteTable,
	actuator: NetworkActuatorPort,
	loop: ArmLoopHooks,
	idleWatchdogStepArmed: Boolean = false
): ArmCommandExecution {
	val holdWorld = EnvHoldWorld(env, loop.approvedTrains, actuator)
	val holdPort =
		DefaultTrainLifecyclePort(
			holdWorld,
			LiveDrainState(env, loop.approvedTrains, loop.snapshotSource),
			{ routeTable },
			env
		)
	if (!idleWatchdogStepArmed) holdPort.holdClock = IdleWorkWatchdog(IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS)
	loop.installHoldEvaluator(holdPort)
	val executor =
		NetworkCommandExecutor(
			actuator,
			loop.admitTrain,
			holdPort,
			switchConditions = EnvironmentSwitchConditions(env),
			emergencyWorld = EnvEmergencyWorld(env, holdWorld)
		)
	val emergencyQueue = EmergencyCommandQueue { loop.snapshotSource().tick }
	env.onRunEnded {
		env.getRoutingServices().getHeldSignalMarks().clearEmergencyStops()
		// Issue #1484 review: a post still queued at the run end belongs to the run that ended; the next run's first
		// drain must not execute it against routes that run may name differently.
		val abandoned = emergencyQueue.drain()
		if (abandoned.isNotEmpty()) {
			logger.warn { "Run end: ${abandoned.size} emergency post(s) still queued were abandoned: $abandoned" }
		}
	}
	return ArmCommandExecution(executor, holdPort, emergencyQueue)
}

/**
 * The executor of a caller with no simulation context (a unit test of the agent stack's applier): on [actuator],
 * admitting through [admitTrain] and holding through [trainLifecyclePort] (`null`: no hold port), with no switch
 * reader, so every `SetSwitch` is refused `CONFLICT` (fail-closed). An arm wiring with a context uses
 * [armCommandExecution] instead.
 */
fun commandExecutorWithoutContext(
	actuator: NetworkActuatorPort,
	admitTrain: (String) -> Unit,
	trainLifecyclePort: TrainLifecyclePort? = null
): NetworkCommandExecutor = NetworkCommandExecutor(actuator, admitTrain, trainLifecyclePort)
