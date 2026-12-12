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
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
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
		val run = wireRoutedRun()

		runWithDispatcher(run.runtime) { run.context.run() }

		val stamps = run.pipeline.stamps.stamps()
		assertStampsOrdered(stamps)
		assertNothingTookOldPath(run.correlationMap, run.oldQueue)
		assertOutcomesMatchDrains(run.outcomes, stamps, run.loop)
	}

	/** One routed `shuntingLoop` run, wired and not started. */
	private class RoutedRun(
		val context: DefaultSimulationContext,
		val loop: ShuntingLoop,
		val pipeline: RoutedPipeline,
		val oldQueue: ActuatorCommandQueue,
		val correlationMap: CommandCorrelationMap,
		val outcomes: MutableList<ActionOutcome>,
		val runtime: DispatcherRuntime = DispatcherRuntime()
	)

	/** A `shuntingLoop` run wired as the LLM arm is wired, paced in lock-step. */
	private fun wireRoutedRun(): RoutedRun {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val lockStep = RoutedLockStep()
		val pipeline =
			RoutedPipeline(
				snapshotSource = loop::latestDispatchLoopSnapshot,
				hooks = lockStep.hooks,
				routeTable = RouteTable.EMPTY
			)
		val correlationMap = CommandCorrelationMap()
		val oldQueue = ActuatorCommandQueue(correlationMap = correlationMap)
		val run = RoutedRun(context, loop, pipeline, oldQueue, correlationMap, CopyOnWriteArrayList())
		val signal = DefaultSnapshotSignal()
		installThreads(run, newApplier(run), newDriver(run, lockStep, signal), lockStep, signal)
		context.setMainProcess(loop)
		return run
	}

	private fun newApplier(run: RoutedRun): DispatchDecisionApplier =
		DispatchDecisionApplier(
			queue = run.oldQueue,
			networkActuator = DefaultNetworkActuatorPort(env = run.context),
			onApproveTrain = run.loop::approveQueuedTrain,
			activeTrainCountProvider = { run.loop.getApprovedTrains().size },
			maxConcurrentTrains = run.loop.stationCapacity,
			onBlockTransition = run.loop::incrementBlockTransition,
			onFailedReservation = run.loop::incrementFailedReservation,
			correlationMap = run.correlationMap,
			actionOutcomeSink = { run.outcomes += it },
			snapshotSource = run.loop::latestDispatchLoopSnapshot,
			routed = run.pipeline,
			routeTable = RouteTable.EMPTY
		)

	private fun newDriver(
		run: RoutedRun,
		lockStep: RoutedLockStep,
		signal: DefaultSnapshotSignal
	): AgentLoopDriver {
		val perception = DefaultNetworkPerceptionPort(env = run.context, activeTrains = run.loop::getApprovedTrains)
		run.loop.snapshotCaptureHook = perception::captureSnapshot
		return AgentLoopDriver(
			perceptionPort = perception,
			planner = lockStep.planner(RuleBasedPlanAdapter(RuleBasedDispatcher(run.loop.stationCapacity))),
			commandQueue = run.oldQueue,
			controller = NoOpSimulationController,
			dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(run.loop::getLatestObservation),
			snapshotSignal = signal,
			isSimActive = run.loop::isSimActive,
			cycleHandOff = run.pipeline.handOff
		)
	}

	/** The control step (drain, then one lock-step) and the driver thread on the run's dispatcher runtime. */
	private fun installThreads(
		run: RoutedRun,
		applier: DispatchDecisionApplier,
		driver: AgentLoopDriver,
		lockStep: RoutedLockStep,
		signal: DefaultSnapshotSignal
	) {
		val loop = run.loop
		loop.controlStepListener =
			ControlStepListener {
				applier.onControlStep()
				lockStep.step(signal)
			}
		run.runtime.install(routed = run.pipeline) {
			while (run.runtime.isActive) {
				if (driver.runCycle()) lockStep.cycleDone()
			}
		}
	}

	/** O ≤ N ≤ D with seq in drain order; in lock-step N = O and D = N + 1. */
	private fun assertStampsOrdered(stamps: List<CommandStamp>) {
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
	}

	/** The `ActuatorCommandQueue` and its correlation map never saw a decision. */
	private fun assertNothingTookOldPath(
		correlationMap: CommandCorrelationMap,
		oldQueue: ActuatorCommandQueue
	) {
		assertThat(correlationMap.size(), name = "old-path correlations").isEqualTo(0)
		assertThat(correlationMap.unattributedApplies, name = "old-path drains").isEqualTo(0L)
		assertThat(oldQueue.approximateSize(), name = "old queue").isEqualTo(0)
	}

	/** Every reported action outcome belongs to a drained low-level command, and trains left the station. */
	private fun assertOutcomesMatchDrains(
		outcomes: List<ActionOutcome>,
		stamps: List<CommandStamp>,
		loop: ShuntingLoop
	) {
		val reported = outcomes.filter { it.phase != ActionPhase.EMITTED }
		assertThat(reported.size, name = "outcomes against drained commands").isEqualTo(stamps.size)
		assertThat(loop.getTrainsExited() > 0, name = "trains exited").isTrue()
	}

	private companion object {
		const val END_TIME = 300L
	}
}
