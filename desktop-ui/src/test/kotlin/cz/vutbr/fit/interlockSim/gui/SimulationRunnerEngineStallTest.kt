/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.StallStartingMainProcess
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.gui.SimulationController.SimulationStatus.STOPPED
import cz.vutbr.fit.interlockSim.gui.conflict.ConflictResolutionPanel
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import kotlinx.coroutines.delay
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The GUI variant of the run watchdog's engine-liveness trigger (Issue #1485, ruling R5, R6 and R8): a run whose
 * simulated time stops and that does not return within the grace period is recorded as failed with
 * [EngineStalledException] and its simulation thread is abandoned -- the editor is never killed. Paused time and an
 * open SEMI_AUTO modal are exempt, and the budget follows the speed setting. The guard reads a fake clock that a
 * manual ticker advances, so the test does not wait for the 120 s floor.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SimulationRunnerEngineStallTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `a spinning run is recorded as engine stalled and its thread is abandoned, not the editor`() {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val context =
			checkNotNull(get<ExampleRegistry>().examples[example])(
				get<SimulationContextFactory>(),
				arrayOf("example", example, END_TIME)
			) as DefaultSimulationContext
		val spin = FaultInjectionProcessFixture.spinAt(SPIN_AT)
		val spinningThread = AtomicReference<Thread>()
		spin.onStall = { spinningThread.set(Thread.currentThread()) }
		context.setMainProcess(StallStartingMainProcess(spin))
		val fakeNanos = AtomicLong(0L)
		context.runHarnessSettings =
			RunHarnessSettings(
				clock = { fakeNanos.get() },
				ticker = {
					delay(1L)
					if (spin.stalled) fakeNanos.addAndGet(STEP_NANOS)
				}
			)
		val runner = SimulationRunner(context)
		try {
			runner.start()

			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
			while (runner.isRunning() && System.nanoTime() < deadline) Thread.sleep(POLL_MILLIS)

			assertThat(runner.isRunning(), name = "the runner let go of the spinning thread").isFalse()
			assertThat(runner.lastFailure is EngineStalledException, name = "last failure ${runner.lastFailure}").isTrue()
			// The last simulated time the run published: the step before the event that spins.
			val stalledAt = (runner.lastFailure as EngineStalledException).simTime
			assertThat(runner.abandonedAt, name = "the abandon time").isEqualTo(stalledAt)
			assertThat(stalledAt in (SPIN_AT - 1.0)..SPIN_AT, name = "stalled at $stalledAt").isTrue()
			assertThat(context.runHarnessSettings.exitAction, name = "the GUI never exits the process").isNull()
			assertThat(spinningThread.get().isAlive, name = "the spinning thread is abandoned, not killed").isTrue()

			// Start again: the context refuses a second run while the abandoned one still executes in it.
			runner.start()
			val restartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
			while (runner.isRunning() && System.nanoTime() < restartDeadline) Thread.sleep(POLL_MILLIS)
			assertThat(runner.isRunning(), name = "the restarted runner ended at once").isFalse()
			assertThat(runner.abandonedAt, name = "a later start clears the abandon time").isNull()
			assertFailure { context.run(runner) }
				.isInstanceOf(IllegalStateException::class)
				.hasMessage(
					"A previous run of this context is still executing (abandoned by the run watchdog); reload the network"
				)
		} finally {
			spin.release()
			spinningThread.get()?.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
			context.close()
		}
	}

	@Test
	fun `a stall whose run returned is not abandoned and keeps its full run JSON through finishAndPersist`(
		@TempDir dir: Path
	) {
		val example = ExampleNames.CERVENY_UJEZD_SYNC
		val context =
			checkNotNull(get<ExampleRegistry>().examples[example])(
				get<SimulationContextFactory>(),
				arrayOf("example", example, END_TIME)
			) as DefaultSimulationContext
		// A grace period the fake clock cannot pass: the cancelled run returns, so the sink never fires.
		val config =
			DispatcherRunConfig
				.fromProperties(properties = mapOf(DispatcherRunConfig.PROP_RUN_ID to "returned-stall")::get)
				.copy(runsRoot = dir.toString(), watchdogGraceSeconds = NO_GRACE_EXPIRY_SECONDS)
		context.scope.declare(config)
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(dir))
		val stuck = FaultInjectionProcessFixture.stuckAt(SPIN_AT)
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
		val stopped = CountDownLatch(1)
		val controller = SimulationController(onStateChanged = { if (it == STOPPED) stopped.countDown() })
		val wiring = SimulationRunWiring(DispatcherControlPanel(), MetricsDashboardPanel(), ConflictResolutionPanel(), null)
		try {
			wiring.stageRunName(example)
			wiring.onRunning(context, null)
			controller.start(context)
			assertThat(stopped.await(WAIT_SECONDS, TimeUnit.SECONDS), name = "the run ended").isTrue()

			val end = controller.lastRunEnd
			assertThat(end?.failure is EngineStalledException, name = "failure ${end?.failure}").isTrue()
			assertThat(end?.abandonedAt, name = "a returned run is not abandoned").isNull()
			wiring.finishRun(RunEndCause.ENGINE_STALLED, null, end?.abandonedAt)
		} finally {
			controller.stop()
			wiring.stopDashboard(manual = false)
			context.close()
		}

		val written = DefaultRunSnapshotStore(dir).readAll(dir).single()
		assertThat(written.endCause).isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(written.countedAutomatics?.get(CountedAutomatic.WATCHDOG_STOP.name), name = "the WATCHDOG act")
			.isEqualTo(1L)
		assertThat(written.railwayOutcome.endTime, name = "the run record's end time").isEqualTo(context.lastRunEndTime)
	}

	@Test
	fun `an abandoned run publishes its abandon time through the controller`() {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val context =
			checkNotNull(get<ExampleRegistry>().examples[example])(
				get<SimulationContextFactory>(),
				arrayOf("example", example, END_TIME)
			) as DefaultSimulationContext
		val spin = FaultInjectionProcessFixture.spinAt(SPIN_AT)
		val spinningThread = AtomicReference<Thread>()
		spin.onStall = { spinningThread.set(Thread.currentThread()) }
		context.setMainProcess(StallStartingMainProcess(spin))
		val fakeNanos = AtomicLong(0L)
		context.runHarnessSettings =
			RunHarnessSettings(
				clock = { fakeNanos.get() },
				ticker = {
					delay(1L)
					if (spin.stalled) fakeNanos.addAndGet(STEP_NANOS)
				}
			)
		val stopped = CountDownLatch(1)
		val controller = SimulationController(onStateChanged = { if (it == STOPPED) stopped.countDown() })
		try {
			controller.start(context)
			assertThat(stopped.await(WAIT_SECONDS, TimeUnit.SECONDS), name = "the run ended").isTrue()
			val failure = controller.lastRunEnd?.failure
			assertThat(failure is EngineStalledException, name = "failure $failure").isTrue()
			assertThat(controller.lastRunEnd?.abandonedAt, name = "the published abandon time")
				.isEqualTo((failure as EngineStalledException).simTime)
		} finally {
			controller.stop()
			spin.release()
			spinningThread.get()?.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
			context.close()
		}
	}

	/**
	 * #1673 review: a user stop that cannot end a spinning run is followed by the abandon. The user stop stays the
	 * cause, the abandon time is attached to it, and the run JSON is the minimal engine-stall record, written while
	 * the kernel still runs, never the full record of `finishAndPersist`.
	 */
	@Test
	fun `a user stop of a spinning run keeps the user stop as the cause and records the stall`(
		@TempDir dir: Path
	) {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val context =
			checkNotNull(get<ExampleRegistry>().examples[example])(
				get<SimulationContextFactory>(),
				arrayOf("example", example, END_TIME)
			) as DefaultSimulationContext
		val config =
			DispatcherRunConfig
				.fromProperties(properties = mapOf(DispatcherRunConfig.PROP_RUN_ID to "stopped-stall")::get)
				.copy(runsRoot = dir.toString())
		context.scope.declare(config)
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(dir))
		val spin = FaultInjectionProcessFixture.spinAt(SPIN_AT)
		val spinningThread = AtomicReference<Thread>()
		val spinning = CountDownLatch(1)
		spin.onStall = {
			spinningThread.set(Thread.currentThread())
			spinning.countDown()
		}
		context.setMainProcess(StallStartingMainProcess(spin))
		val fakeNanos = AtomicLong(0L)
		// The fake clock runs only after the user stop. From the start of the spin it would let the watchdog abandon
		// the run within milliseconds, before a test thread on a loaded machine reaches the stop.
		val userStopped = AtomicBoolean(false)
		context.runHarnessSettings =
			RunHarnessSettings(
				clock = { fakeNanos.get() },
				ticker = {
					delay(1L)
					if (userStopped.get()) fakeNanos.addAndGet(STEP_NANOS)
				}
			)
		val stopped = CountDownLatch(1)
		val controller = SimulationController(onStateChanged = { if (it == STOPPED) stopped.countDown() })
		val wiring = SimulationRunWiring(DispatcherControlPanel(), MetricsDashboardPanel(), ConflictResolutionPanel(), null)
		try {
			wiring.stageRunName(example)
			wiring.onRunning(context, null)
			controller.start(context)
			assertThat(spinning.await(WAIT_SECONDS, TimeUnit.SECONDS), name = "the run spins").isTrue()
			controller.stop()
			userStopped.set(true)
			assertThat(stopped.await(WAIT_SECONDS, TimeUnit.SECONDS), name = "the run ended").isTrue()

			val end = checkNotNull(controller.lastRunEnd) { "the run end" }
			assertThat(end.stoppedByUser, name = "stopped by the user").isTrue()
			assertThat(end.abandonedAt, name = "the abandon time").isNotNull()
			assertThat(RunFailureEnd.guiRunEndCause(end), name = "end cause").isEqualTo(RunEndCause.MANUAL_STOP)
			wiring.finishRun(RunFailureEnd.guiRunEndCause(end), null, end.abandonedAt)
		} finally {
			wiring.stopDashboard(manual = true)
			spin.release()
			spinningThread.get()?.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
			context.close()
		}

		val written = DefaultRunSnapshotStore(dir).readAll(dir).single()
		assertThat(written.endCause, name = "the persisted end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
	}

	@Test
	fun `abandoning a stalled run clears the ShuntingLoop liveness flag`() {
		val context =
			checkNotNull(get<ExampleRegistry>().examples[ExampleNames.SHUNTING_LOOP])(
				get<SimulationContextFactory>(),
				arrayOf("example", ExampleNames.SHUNTING_LOOP, LONG_END_TIME)
			) as DefaultSimulationContext
		val loop = context.mainProcess as ShuntingLoop
		val runner = SimulationRunner(context)
		var simThread: Thread? = null
		try {
			runner.start()
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
			while (!loop.isSimActive() && System.nanoTime() < deadline) Thread.sleep(POLL_MILLIS)
			assertThat(loop.isSimActive(), name = "the run is live").isTrue()
			simThread = Thread.getAllStackTraces().keys.firstOrNull { it.name.startsWith(SIMULATION_THREAD) && it.isAlive }

			context.runHarnessSettings.engineStallSink(EngineStallReport(STALL_TIME))

			assertThat(loop.isSimActive(), name = "the liveness flag is down").isFalse()
			assertThat(runner.isRunning(), name = "the runner let go of the thread").isFalse()
			assertThat(runner.lastFailure is EngineStalledException, name = "last failure ${runner.lastFailure}").isTrue()
		} finally {
			// runner.stop() can no longer reach the thread once the sink released it.
			simThread?.interrupt()
			simThread?.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
			context.close()
		}
	}

	@Test
	fun `the budget pace follows the speed, a pause is exempt and a waiting SEMI_AUTO row is not`() {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val context =
			checkNotNull(get<ExampleRegistry>().examples[example])(
				get<SimulationContextFactory>(),
				arrayOf("example", example, END_TIME)
			) as DefaultSimulationContext
		val stuck = FaultInjectionProcessFixture.stuckAt(SPIN_AT)
		context.setMainProcess(StallStartingMainProcess(stuck))
		// The real clock: the watchdog cannot fire within this test.
		val runner = SimulationRunner(context)
		runner.speedMultiplier = HALF_SPEED
		runner.requestPause()
		try {
			runner.start()

			assertThat(runner.watchdogPace(), name = "wall seconds per simulated second at 0.5x").isEqualTo(2.0)
			assertThat(runner.isWallClockExempt(), name = "paused").isTrue()
			runner.requestResume()
			assertThat(runner.isWallClockExempt(), name = "running").isFalse()
			// Issue #1619: a waiting SEMI_AUTO row is no exemption; the simulation never waits for the operator.
			val rows = context.scope.get<SemiAutoRowHolder>()
			rows.hold(LowLevelBatch(0L, 0L, 0L, listOf(LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))), "admit T1")
			assertThat(runner.isWallClockExempt(), name = "a row waits").isFalse()
		} finally {
			runner.stop()
			context.close()
		}
	}

	private companion object {
		const val END_TIME = "600"
		const val LONG_END_TIME = "100000"
		const val STALL_TIME = 12.0
		const val NO_GRACE_EXPIRY_SECONDS = 1.0e9
		const val SPIN_AT = 5.0
		const val STEP_NANOS = 10_000_000_000L
		const val WAIT_SECONDS = 30L
		const val POLL_MILLIS = 10L
		const val HALF_SPEED = 0.5
		const val SIMULATION_THREAD = "SimulationRunner-sim"
	}
}
