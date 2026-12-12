/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerCapabilities
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The tests mode of the dispatcher runtime (Issue #1585, PR 1): the same [DispatcherRuntime] as production, with an
 * injected executor that records the driver threads it builds. Every wait is a condition (a latch or a thread join)
 * under a deadlock guard; no wait relies on the simulation being slower than the dispatcher: the runs are
 * lock-stepped ([RoutedLockStep]).
 */
@Tag("integration-test")
@DisplayName("DispatcherRuntime in tests mode: first observation and ten runs in one JVM (#1585)")
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class DispatcherRuntimeLockStepRunsTest : DispatcherKoinTestBase() {
	/** The injected executor: daemon threads as production builds them, recorded so the test can join them. */
	private class RecordingThreads : (String, Runnable) -> Thread {
		val threads = CopyOnWriteArrayList<Thread>()

		override fun invoke(
			name: String,
			body: Runnable
		): Thread = Thread(body, name).apply { isDaemon = true }.also { threads += it }

		/** Joins every recorded thread; the guard only bounds a deadlock. */
		fun joinAll() =
			threads.forEach {
				it.join(GUARD_MILLIS)
				check(!it.isAlive) { "${it.name} still alive after the stop" }
			}
	}

	@Test
	fun `the planner is not called before the first published observation and is called after it`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val scripted = ScriptedPlanner.silent("first-observation")
		val signal = DefaultSnapshotSignal()
		val driver = driverOf(context, loop, scriptedPlanner(scripted, loop), ActuatorCommandQueue(), signal, null)
		val threads = RecordingThreads()
		val runtime = DispatcherRuntime(threads)
		val idleCycles = CountDownLatch(IDLE_CYCLES_BEFORE_SIGNAL)
		val plannedCycle = CountDownLatch(1)
		runtime.install {
			AgentDriverLoop(
				isActive = runtime::isActive,
				runCycle = {
					driver.runCycle().also { worked -> if (worked) plannedCycle.countDown() else idleCycles.countDown() }
				}
			).run()
		}

		runtime.start()
		try {
			check(idleCycles.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the driver never cycled" }
			assertThat(scripted.calledTicks.size, name = "planner calls before the first observation").isEqualTo(0)

			signal.signal()

			assertThat(plannedCycle.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "a planned cycle").isTrue()
			assertThat(scripted.calledTicks.size, name = "planner calls after it").isGreaterThanOrEqualTo(1)
		} finally {
			runtime.stop()
			threads.joinAll()
		}
	}

	@Test
	fun `ten lock-stepped runs started and stopped in one JVM leave no dispatcher or routing thread alive`() {
		repeat(RUNS) { index ->
			val threads = RecordingThreads()
			val run = wireRoutedRun(DispatcherRuntime(threads))

			runWithDispatcher(run.runtime) { run.context.run() }
			threads.joinAll()

			assertThat(threads.threads.size, name = "run $index driver threads").isEqualTo(1)
			assertThat(
				run.pipeline.stamps
					.stamps()
					.size,
				name = "run $index commands drained"
			).isGreaterThan(0)
			assertThat(liveThreadNamed(DispatcherRuntime.DRIVER_THREAD_NAME), name = "run $index driver alive").isFalse()
			assertThat(liveThreadNamed(RoutingThread.THREAD_NAME), name = "run $index routing thread alive").isFalse()
		}
	}

	/** One routed `shuntingLoop` run on its own runtime, wired and not started. */
	private class RoutedRun(
		val context: DefaultSimulationContext,
		val pipeline: RoutedPipeline,
		val runtime: DispatcherRuntime
	)

	/** A `shuntingLoop` run wired as the LLM arm is (routed pipeline, rule-based planner), paced in lock-step. */
	private fun wireRoutedRun(runtime: DispatcherRuntime): RoutedRun {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val lockStep = RoutedLockStep()
		val pipeline =
			RoutedPipeline(
				snapshotSource = loop::latestDispatchLoopSnapshot,
				routeTable = RouteTable.EMPTY,
				hooks = lockStep.hooks
			)
		pipeline.closeRunsAtRunEnd(context)
		val oldQueue = ActuatorCommandQueue(correlationMap = CommandCorrelationMap())
		val signal = DefaultSnapshotSignal()
		val planner = lockStep.planner(RuleBasedPlanAdapter(RuleBasedDispatcher(loop.stationCapacity)))
		val driver = driverOf(context, loop, planner, oldQueue, signal, pipeline)
		val applier =
			DispatchDecisionApplier(
				queue = oldQueue,
				networkActuator = DefaultNetworkActuatorPort(env = context),
				onApproveTrain = { loop.approveQueuedTrain(it) },
				activeTrainCountProvider = { loop.getApprovedTrains().size },
				maxConcurrentTrains = loop.stationCapacity,
				snapshotSource = loop::latestDispatchLoopSnapshot,
				routed = pipeline,
				routeTable = RouteTable.EMPTY
			)
		loop.controlStepListener =
			ControlStepListener {
				applier.onControlStep()
				lockStep.step(signal)
			}
		runtime.install(routed = pipeline) {
			AgentDriverLoop(
				isActive = runtime::isActive,
				runCycle = { driver.runCycle().also { worked -> if (worked) lockStep.cycleDone() } }
			).run()
		}
		context.setMainProcess(loop)
		return RoutedRun(context, pipeline, runtime)
	}

	private fun driverOf(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		planner: DispatcherPlanner,
		queue: ActuatorCommandQueue,
		signal: DefaultSnapshotSignal,
		pipeline: RoutedPipeline?
	): AgentLoopDriver {
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		return AgentLoopDriver(
			perceptionPort = perception,
			planner = planner,
			commandQueue = queue,
			controller = NoOpSimulationController,
			dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(loop::getLatestObservation),
			snapshotSignal = signal,
			isSimActive = { true },
			cycleHandOff = pipeline?.handOff
		)
	}

	/** The [ScriptedPlanner] source as a dispatcher planner: called with the loop's latest snapshot, never acting. */
	private fun scriptedPlanner(
		scripted: ScriptedPlanner,
		loop: ShuntingLoop
	): DispatcherPlanner =
		object : DispatcherPlanner {
			override val capabilities =
				PlannerCapabilities(
					name = "Scripted",
					isAsynchronous = false,
					maxSpeedMultiplier = PlannerCapabilities.UNRESTRICTED
				)

			override suspend fun plan(observation: DispatchObservation): List<DispatchDecision> {
				scripted.commandsAt(loop.latestDispatchLoopSnapshot())
				return emptyList()
			}
		}

	private companion object {
		const val END_TIME = 60L
		const val RUNS = 10
		const val IDLE_CYCLES_BEFORE_SIGNAL = 3
		const val GUARD_SECONDS = 30L
		const val GUARD_MILLIS = GUARD_SECONDS * 1_000L

		fun liveThreadNamed(name: String): Boolean =
			Thread.getAllStackTraces().keys.any { it.isAlive && it.name.startsWith(name) }
	}
}
