/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.testutil.DispatcherThreads
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.delay
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Only `main` may end the process for the run watchdog's engine-liveness trigger (Issue #1485): the headless entry
 * points `Main.runExample`, `Main.runExampleContext` and `Main.loadSim` take an exit action that defaults to `null`,
 * so an in-process caller such as a test can never be ended by the watchdog. The `sim` mode's run calls an injected
 * exit action with code 3 when the trigger ends its run.
 */
@DisplayName("Main: the run watchdog's exit action is null unless main installs it (Issue #1485)")
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MainEngineStallExitTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun multiTrainLoopContext(): DefaultSimulationContext {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		return factory(get<SimulationContextFactory>(), arrayOf("example", example, END_TIME)) as DefaultSimulationContext
	}

	@Test
	@DisplayName("runExample hands runExampleContext no exit action by default")
	fun runExampleDefaultsToNoExitAction() {
		val main = spyk(get<Main>())

		main.runExample(arrayOf("example", ExampleNames.MULTI_TRAIN_LOOP, SHORT_END_TIME))

		verify { main.runExampleContext(any(), any(), any(), null) }
	}

	@Test
	@DisplayName("runExampleContext with the default leaves the run harness without an exit action")
	fun runExampleContextLeavesNoExitAction() {
		val context = multiTrainLoopContext()

		get<Main>().runExampleContext(context, SHORT_END_TIME.toDouble(), ExampleNames.MULTI_TRAIN_LOOP)

		assertThat(context.runHarnessSettings.exitAction, name = "exit action").isNull()
	}

	@Test
	@DisplayName("a sim run the engine-liveness trigger ends calls the injected exit action with 3")
	fun simRunStallCallsTheExitActionWithThree(
		@TempDir runsRoot: Path
	) {
		val context = multiTrainLoopContext().tracked()
		// Issue #1625: a sim run writes its run JSON; keep it out of the working directory.
		context.scope.declare(DispatcherRunConfig(runsRoot = runsRoot.toString()))
		val stuck = FaultInjectionProcessFixture.stuckAt(STALL_AT)
		context.setMainProcess(StallStartingMainProcess(stuck))
		val fakeNanos = AtomicLong(0L)
		context.runHarnessSettings =
			RunHarnessSettings(
				clock = { fakeNanos.get() },
				ticker = {
					delay(1L)
					if (stuck.stalled) fakeNanos.addAndGet(STEP_NANOS)
				}
			)
		val exits = CopyOnWriteArrayList<Int>()
		// Main arms the watchdog from the system properties, overwriting any setting made on the harness above: a
		// huge grace period keeps the guard's own exit from firing, so the one call is the returned path's.
		val graceProperty = DispatcherRunConfig.PROP_WATCHDOG_GRACE_SECONDS
		val previousGrace = System.getProperty(graceProperty)
		System.setProperty(graceProperty, HUGE_GRACE_SECONDS)
		val outcome =
			try {
				get<Main>().runSimulationContext(context, exitAction = { exits += it })
			} finally {
				if (previousGrace == null) System.clearProperty(graceProperty) else System.setProperty(graceProperty, previousGrace)
			}

		assertThat(outcome).isEqualTo(RunOutcome.ENGINE_STALLED)
		assertThat(exits.toList(), name = "exit action calls").isEqualTo(listOf(ENGINE_STALLED_EXIT_CODE))
	}

	/**
	 * #1673 review: like the GUI's abandon (ruling #1586, "ADDED"), the headless stall sink stops the dispatcher
	 * runtime and joins its thread, bounded, before it writes the minimal run JSON, and passes on the join time-out.
	 */
	@Test
	@DisplayName("the headless stall sink stops and joins the dispatcher thread before it writes the run JSON")
	fun headlessStallSinkStopsAndJoinsTheDispatcher(
		@TempDir dir: Path
	) {
		val example = ExampleNames.SHUNTING_LOOP
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		val context =
			factory(get<SimulationContextFactory>(), arrayOf("example", example, END_TIME)) as DefaultSimulationContext
		val config =
			DispatcherRunConfig.fromProperties(
				properties = mapOf(DispatcherRunConfig.PROP_RUN_ID to "headless-stall")::get
			)
		context.scope.declare(config.copy(runsRoot = dir.toString()))
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(dir))
		val runtime = checkNotNull(context.scope.dispatcherRuntimeOrNull()) { "no dispatcher runtime published" }
		runtime.start()
		try {
			get<Main>().headlessEngineStallSink(context, example)(EngineStallReport(STALL_AT))

			assertThat(runtime.isActive, name = "runtime flag after the sink").isFalse()
			assertThat(DispatcherThreads.live(), name = "dispatcher threads alive after the sink").isEmpty()
		} finally {
			runtime.stop()
			context.close()
		}

		val written = DefaultRunSnapshotStore(dir).readAll(dir).single()
		assertThat(written.endCause, name = "end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(written.dispatcherJoinTimeoutSeconds, name = "join time-out").isNull()
	}

	/**
	 * #1673 review: the sink's other join branch - a bound the join cannot fit. The bound comes from the run's
	 * watchdog grace period (the run harness settings, resolved by [WatchdogSettings.joinBoundSeconds]); the headless
	 * join times out and the persisted minimal run JSON carries the bound as `dispatcherJoinTimeoutSeconds` beside
	 * the `ENGINE_STALLED` cause. Modeled on the join-fit case above; the driver blocks, ignoring the stop, until
	 * [BlockingRuntime.releaseAndJoin].
	 */
	@Test
	@DisplayName("the headless stall sink records the join time-out of a bound its join could not fit")
	fun headlessStallSinkRecordsTheJoinTimeoutItsBoundCouldNotFit(
		@TempDir dir: Path
	) {
		val context = multiTrainLoopContext()
		context.scope.declare(DispatcherRunConfig(runId = "headless-stall-overflow", runsRoot = dir.toString()))
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(dir))
		context.runHarnessSettings =
			context.runHarnessSettings.copy(watchdog = WatchdogSettings(graceSeconds = JOIN_BOUND_SECONDS))
		val blocking = BlockingRuntime()
		// Published before the run wires its own runtime, as DispatcherJoinAtRunEndTest's join-time-out cases do:
		// the sink then sees this blocked runtime and its join cannot fit the bound.
		context.scope.publish(blocking.runtime)
		blocking.runtime.start()
		try {
			get<Main>().headlessEngineStallSink(context, ExampleNames.MULTI_TRAIN_LOOP)(EngineStallReport(STALL_AT))

			assertThat(blocking.runtime.isActive, name = "runtime flag after the sink").isFalse()
			assertThat(blocking.driverAlive, name = "driver thread left behind by its timed-out join").isTrue()
		} finally {
			blocking.releaseAndJoin()
			context.close()
		}

		val written = DefaultRunSnapshotStore(dir).readAll(dir).single()
		assertThat(written.endCause, name = "end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(written.dispatcherJoinTimeoutSeconds, name = "join time-out").isEqualTo(JOIN_BOUND_SECONDS)
	}

	/**
	 * A dispatcher runtime whose driver blocks, ignoring the stop, until [releaseAndJoin]; its thread's [start]
	 * returns only once the action has entered, so the sink's join always finds the thread alive.
	 */
	private class BlockingRuntime {
		private val entered = CountDownLatch(1)
		private val release = Semaphore(0)
		private val thread = AtomicReference<Thread?>()
		val runtime =
			DispatcherRuntime { name, body -> EnteringThread(body, name, entered).also { thread.set(it) } }
				.apply {
					install {
						entered.countDown()
						release.acquireUninterruptibly()
					}
				}

		/** Whether the driver thread is still alive: the sink must have left it behind when the join timed out. */
		val driverAlive: Boolean get() = thread.get()?.isAlive == true

		fun releaseAndJoin() {
			release.release()
			thread.get()?.join(GUARD_MILLIS)
		}
	}

	/** A daemon driver thread whose [start] returns once the driver action has counted [entered] down. */
	private class EnteringThread(
		body: Runnable,
		name: String,
		private val entered: CountDownLatch
	) : Thread(body, name) {
		init {
			isDaemon = true
		}

		override fun start() {
			super.start()
			check(entered.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the driver action never entered" }
		}
	}

	private companion object {
		const val END_TIME = "600"
		const val HUGE_GRACE_SECONDS = "1000000000"
		const val SHORT_END_TIME = "30"
		const val STALL_AT = 5.0
		const val STEP_NANOS = 10_000_000_000L
		const val JOIN_BOUND_SECONDS = 0.05
		const val GUARD_SECONDS = 30L
		const val GUARD_MILLIS = 30_000L
	}
}
