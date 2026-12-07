/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): a real shuntingLoop run through the dispatcher thread, the routing thread and the drain.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ADR part 1, "Named tests", row "R8 threaded stamps": a `shuntingLoop` run wired as the LLM arm is wired (the
 * dispatcher thread hands each cycle to the routing thread, which posts to the low-level queue; the simulation
 * drains it at the control step). The planner is the rule-based one, so the run needs no model; what is under
 * test is the path, not the planner.
 *
 * The run is paced in lock-step ([RoutedLockStep]) on the real threads. Unpaced, the simulation never waits, so how
 * far it outruns the dispatcher and routing threads depends on the machine: on a slow CI runner the run ended before
 * the first batch was routed and nothing was drained. That the simulation never waits for the routing thread is
 * pinned by `RoutingThreadNeverBlocksOnCaptureTest` and `RoutingThreadTimingTest`.
 *
 * - O ≤ N ≤ D for every recorded command, with seq in drain order; in lock-step every batch is translated on the
 *   tick it observed (N = O) and drained at the next control step (D = N + 1);
 * - nothing takes the old path: the `ActuatorCommandQueue` and its correlation map never see a decision, and
 *   every action outcome the applier reported belongs to a drained low-level command.
 */
@Tag("integration-test")
class RoutedShuntingLoopStampsTest : DispatcherKoinTestBase() {
	@Test
	fun `every command of a threaded shuntingLoop run has O at most N at most D and none takes the old path`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		val correlationMap = CommandCorrelationMap()
		val oldQueue = ActuatorCommandQueue(correlationMap = correlationMap)
		val lockStep = RoutedLockStep()
		val pipeline = RoutedPipeline(snapshotSource = loop::latestDispatchLoopSnapshot, hooks = lockStep.hooks)
		val outcomes = CopyOnWriteArrayList<ActionOutcome>()
		val applier =
			DispatchDecisionApplier(
				queue = oldQueue,
				networkActuator = DefaultNetworkActuatorPort(env = context),
				onApproveTrain = loop::approveQueuedTrain,
				activeTrainCountProvider = { loop.getApprovedTrains().size },
				maxConcurrentTrains = loop.stationCapacity,
				onBlockTransition = loop::incrementBlockTransition,
				onFailedReservation = loop::incrementFailedReservation,
				correlationMap = correlationMap,
				actionOutcomeSink = { outcomes += it },
				snapshotSource = loop::latestDispatchLoopSnapshot,
				routed = pipeline
			)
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

		val stamps = pipeline.stamps.stamps()
		assertThat(stamps.size, name = "commands drained").isGreaterThan(0)
		assertThat(stamps.map { it.seq }, name = "seq").isEqualTo(stamps.indices.map { it.toLong() })
		assertThat(
			stamps.filterNot { it.observedTick <= it.snapshotTick && it.snapshotTick <= it.drainTick },
			name = "commands breaking O <= N <= D"
		).isEmpty()
		assertThat(
			stamps.filterNot { it.snapshotTick == it.observedTick && it.drainTick == it.snapshotTick + 1 },
			name = "commands not drained one control step after their observed tick"
		).isEmpty()
		assertThat(correlationMap.size(), name = "old-path correlations").isEqualTo(0)
		assertThat(correlationMap.unattributedApplies, name = "old-path drains").isEqualTo(0L)
		assertThat(oldQueue.approximateSize(), name = "old queue").isEqualTo(0)
		val reported = outcomes.filter { it.phase != ActionPhase.EMITTED }
		assertThat(reported.size, name = "outcomes against drained commands").isEqualTo(stamps.size)
		assertThat(loop.getTrainsExited() > 0, name = "trains exited").isTrue()
	}

	private companion object {
		const val END_TIME = 300L
	}
}
