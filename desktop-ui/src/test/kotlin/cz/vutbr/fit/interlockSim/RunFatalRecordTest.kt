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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isIn
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.matches
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.Severity
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.StallingProcessFixture
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.github.oshai.kotlinlogging.KotlinLogging
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.loadKoinModules
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.name

/**
 * FATAL visibility in every run record (Issue #1625, SP10.4) and the JVM `sim` mode's run JSON (owner ruling R39).
 * The failing run is the #1451 fixture ([FaultInjectionProcessFixture]): its FATAL `SimulationException` ends the
 * run with [RunEndCause.PROCESS_FAILED], which the run's one end cause (#1586) decides.
 */
@DisplayName("A run JSON records the FATALs its run logged; the sim mode writes one (#1625)")
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RunFatalRecordTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** Main process: starts [fault] and then holds one time unit per step until the fault ends the run. */
	private class FaultStartingMainProcess(
		private val fault: FaultInjectionProcessFixture
	) : LoopProcess() {
		override suspend fun startAction() {
			activate(fault)
		}

		override suspend fun iteration() {
			// Nothing to do: the fault ends the run.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	fun `a failed example run records its FATAL count, its first message and PROCESS_FAILED, with exit code 1`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(END_TIME).inRunsRoot(root)
		context.setMainProcess(FaultStartingMainProcess(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "T-fault")))

		val outcome = get<Main>().runExampleContext(context, END_TIME.toDouble(), ExampleNames.MULTI_TRAIN_LOOP)

		assertThat(outcome.exitCode, name = "exit code").isEqualTo(1)
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.PROCESS_FAILED)
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count").isNotNull().isGreaterThanOrEqualTo(1L)
		assertThat(snapshot.capturedFatalSimExceptionFirstMessage, name = "first FATAL")
			.isNotNull()
			.contains("[FATAL]: Fault injected into process T-fault at time")
	}

	@Test
	fun `a natural example run records the FATAL count 0 and the key is present`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(SHORT_END_TIME).inRunsRoot(root)

		val outcome = get<Main>().runExampleContext(context, SHORT_END_TIME.toDouble(), ExampleNames.MULTI_TRAIN_LOOP)

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.COMPLETED)
		assertThat(DefaultRunSnapshotStore(root).readAll(root).single().capturedFatalSimExceptionCount, name = "count")
			.isEqualTo(0L)
		assertThat(Files.readString(singleJson(root)), name = "raw JSON").contains("\"capturedFatalSimExceptionCount\": 0")
	}

	@Test
	fun `a natural sim run writes its run JSON under no_dispatcher as timestamp and run id, source NONE`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(SHORT_END_TIME).inRunsRoot(root)

		val outcome = get<Main>().runSimulationContext(context, null, SIM_RUN_NAME)

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.COMPLETED)
		// A loop that announces its end time is not caught by RecordedRun.endedEarly (ruling D3).
		assertThat(readSingle(root).endCause, name = "end cause")
			.isIn(RunEndCause.STARVED, RunEndCause.NATURAL_COMPLETION)
		val file = singleJson(root)
		assertThat(file.parent.name, name = "arm folder").isEqualTo("no_dispatcher")
		assertThat(file.parent.parent, name = "runs root").isEqualTo(root)
		assertThat(file.name, name = "file name").matches(Regex("""\d{8}-\d{6}-$RUN_ID\.json"""))
		val snapshot = readSingle(root)
		assertThat(snapshot.example, name = "example").isEqualTo(SIM_RUN_NAME)
		assertThat(snapshot.commandSource?.kind, name = "command source").isEqualTo(CommandSourceKind.NONE)
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count").isEqualTo(0L)
		assertThat(snapshot.schemaVersion, name = "schema").isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
		assertThat(snapshot.javaRuntimeVersion, name = "JVM version").isEqualTo(System.getProperty("java.runtime.version"))
		assertThat(CleanRunRule.violations(snapshot), name = "violations")
			.contains(CleanRunRule.Violation.NO_COMMAND_SOURCE)
	}

	@Test
	fun `a failed sim run writes its run JSON with PROCESS_FAILED and its FATAL, and still throws`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(END_TIME).inRunsRoot(root)
		context.setMainProcess(FaultStartingMainProcess(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "T-fault")))

		// The failure still reaches loadSim, which logs it and returns TERMINATED_EARLY (Issue #1988).
		assertFailure { get<Main>().runSimulationContext(context, null, SIM_RUN_NAME) }
			.isInstanceOf(ProcessFailedException::class)

		val snapshot = readSingle(root)
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.PROCESS_FAILED)
		assertThat(snapshot.processFailure?.processName, name = "failed process").isNotNull().contains("T-fault")
		assertThat(snapshot.commandSource?.kind, name = "command source").isEqualTo(CommandSourceKind.NONE)
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count").isNotNull().isGreaterThanOrEqualTo(1L)
		assertThat(snapshot.capturedFatalSimExceptionFirstMessage, name = "first FATAL").isNotNull().contains("[FATAL]:")
	}

	@Test
	fun `loadSim returns TERMINATED_EARLY when the run throws a simulation failure`(
		@TempDir root: Path
	) {
		val failing = multiTrainLoop(END_TIME).inRunsRoot(root)
		failing.setMainProcess(FaultStartingMainProcess(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "T-fault")))
		val factory = mockk<SimulationContextFactory>()
		every { factory.createContext(any<EditingContext>()) } returns failing
		loadKoinModules(module { single<SimulationContextFactory> { factory } })

		val outcome = get<Main>().loadSim(arrayOf("sim", LAYOUT))

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.TERMINATED_EARLY)
	}

	@Test
	fun `a sim run whose process throws a plain exception counts the run's FATAL`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(END_TIME).inRunsRoot(root)
		val plain = IllegalStateException("plain process failure")
		context.setMainProcess(FaultStartingMainProcess(FaultInjectionProcessFixture(FAIL_AT, plain, "T-plain")))

		assertFailure { get<Main>().runSimulationContext(context, null, SIM_RUN_NAME) }
			.isInstanceOf(ProcessFailedException::class)

		val snapshot = readSingle(root)
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.PROCESS_FAILED)
		// The raw failure carries no marker: the FATAL is the ProcessFailedException the sim mode logs in the run.
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count").isNotNull().isGreaterThanOrEqualTo(1L)
		assertThat(snapshot.capturedFatalSimExceptionFirstMessage, name = "first FATAL")
			.isNotNull()
			.contains("ProcessFailedException[FATAL]:")
	}

	@Test
	fun `a sim run the engine-liveness trigger ended counts its stall as a FATAL`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(END_TIME).inRunsRoot(root)
		val stuck = FaultInjectionProcessFixture.stuckAt(FAIL_AT)
		context.setMainProcess(StallStartingMainProcess(stuck))
		context.runHarnessSettings = stallingHarness(stuck)
		val exits = CopyOnWriteArrayList<Int>()

		val outcome =
			withGraceSeconds(HUGE_GRACE_SECONDS) {
				get<Main>().runSimulationContext(context, { exits += it }, SIM_RUN_NAME)
			}

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.ENGINE_STALLED)
		val snapshot = readSingle(root)
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count").isNotNull().isGreaterThanOrEqualTo(1L)
		assertThat(snapshot.capturedFatalSimExceptionFirstMessage, name = "first FATAL")
			.isNotNull()
			.contains("EngineStalledException[FATAL]:")
	}

	@Test
	fun `a sim run that spins past the grace writes one minimal ENGINE_STALLED run JSON before the exit`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(END_TIME).inRunsRoot(root)
		val spin = FaultInjectionProcessFixture.spinAt(FAIL_AT)
		context.setMainProcess(StallStartingMainProcess(spin))
		context.runHarnessSettings = stallingHarness(spin)
		val exits = CopyOnWriteArrayList<Int>()
		val filesAtExit = CopyOnWriteArrayList<Int>()
		// The recording exit action ends no JVM: it notes what the sink wrote, then lets the spinning run return late.
		val exitAction: (Int) -> Unit = { code ->
			if (exits.isEmpty()) filesAtExit += jsonFiles(root).size
			exits += code
			spin.release()
		}

		val outcome =
			try {
				withGraceSeconds(SMALL_GRACE_SECONDS) { get<Main>().runSimulationContext(context, exitAction, SIM_RUN_NAME) }
			} finally {
				spin.release()
			}

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.ENGINE_STALLED)
		assertThat(exits.first(), name = "first exit code").isEqualTo(ENGINE_STALLED_EXIT_CODE)
		assertThat(filesAtExit.toList(), name = "run JSONs when the guard's exit came").isEqualTo(listOf(1))
		// The late return wrote no second file: the sink and the run's own write share one claim.
		val snapshot = readSingle(root)
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(snapshot.runId, name = "run id").isEqualTo(RUN_ID)
		assertThat(snapshot.example, name = "example").isEqualTo(SIM_RUN_NAME)
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count, measured").isNotNull()
		assertThat(snapshot.javaRuntimeVersion, name = "JVM version").isEqualTo(System.getProperty("java.runtime.version"))
	}

	@Test
	fun `an example run the engine-liveness trigger ended counts its stall as a FATAL`(
		@TempDir root: Path
	) {
		// The example mode arms the watchdog from the scope's config: a huge grace lets the cancelled run return.
		val context = multiTrainLoop(END_TIME).inRunsRoot(root, HUGE_GRACE_SECONDS.toDouble())
		val stuck = FaultInjectionProcessFixture.stuckAt(FAIL_AT)
		context.setMainProcess(StallStartingMainProcess(stuck))
		context.runHarnessSettings = stallingHarness(stuck)

		val outcome = get<Main>().runExampleContext(context, END_TIME.toDouble(), ExampleNames.MULTI_TRAIN_LOOP)

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.ENGINE_STALLED)
		val snapshot = readSingle(root)
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count").isNotNull().isGreaterThanOrEqualTo(1L)
		assertThat(snapshot.capturedFatalSimExceptionFirstMessage, name = "first FATAL")
			.isNotNull()
			.contains("EngineStalledException[FATAL]:")
	}

	/** Main process: at [stopAt] it ends the run through [env]'s `errorStop`, as a stalled or misrouted train does. */
	private class ErrorStoppingMainProcess(
		private val env: SimulationEnvironment,
		private val stopAt: Double
	) : LoopProcess() {
		override suspend fun iteration() {
			if (time() >= stopAt) env.errorStop(SimulationException("Injected error stop at time ${time()}"))
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	fun `a sim run that an errorStop ended is written TERMINATED_EARLY, not as a natural end`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(END_TIME).inRunsRoot(root)
		context.setMainProcess(ErrorStoppingMainProcess(context, FAIL_AT))

		val outcome = get<Main>().runSimulationContext(context, null, SIM_RUN_NAME)

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.TERMINATED_EARLY)
		val snapshot = readSingle(root)
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.TERMINATED_EARLY)
		// Ruling D2: errorStop logs its error through the logger, so the capture sees the stop's FATAL.
		assertThat(snapshot.capturedFatalSimExceptionCount, name = "FATAL count").isNotNull().isGreaterThanOrEqualTo(1L)
		assertThat(snapshot.capturedFatalSimExceptionFirstMessage, name = "first FATAL").isNotNull().contains("[FATAL]:")
	}

	/** Main process: it sleeps for ever after one step, so the run ends with no event left. */
	private class DrainingMainProcess : LoopProcess() {
		override suspend fun iteration() {
			// Nothing to do: the run ends when this process sleeps.
		}

		override suspend fun interLoopSleep() {
			passivate()
		}
	}

	@Test
	fun `a sim run that ran out of events before its end time is terminated early`(
		@TempDir root: Path
	) {
		val context = multiTrainLoop(END_TIME).inRunsRoot(root)
		context.setMainProcess(DrainingMainProcess())

		val outcome = get<Main>().runSimulationContext(context, null, SIM_RUN_NAME)

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.TERMINATED_EARLY)
		assertThat(readSingle(root).endCause, name = "end cause").isEqualTo(RunEndCause.TERMINATED_EARLY)
	}

	/**
	 * Main process of an earlier run: starts a thread of its run that logs a FATAL every few milliseconds until
	 * [stopSpinning] (an abandoned, still spinning run), then error-stops its own run at [stopAt].
	 */
	private class SpinnerStartingMainProcess(
		private val env: SimulationEnvironment,
		private val stopAt: Double,
		private val logged: AtomicLong,
		private val stopSpinning: AtomicBoolean
	) : LoopProcess() {
		lateinit var spinner: Thread

		override suspend fun startAction() {
			spinner =
				Thread({
					while (!stopSpinning.get()) {
						fatalLogger.error(SimulationException(Severity.FATAL, "spinning earlier run", null, null)) {
							"a FATAL of an earlier run"
						}
						logged.incrementAndGet()
						Thread.sleep(SPIN_MILLIS)
					}
				}, "fatal-record-earlier-run").also {
					it.isDaemon = true
					it.start()
				}
			// The run reaches its error stop within milliseconds: let the spinner log once inside the run first.
			while (logged.get() == 0L) Thread.sleep(1L)
		}

		override suspend fun iteration() {
			if (time() >= stopAt) env.errorStop(SimulationException("Injected error stop at time ${time()}"))
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	fun `two runs in one JVM do not count each other's FATALs, and a thread the run started is counted`(
		@TempDir earlierRoot: Path,
		@TempDir laterRoot: Path
	) {
		val logged = AtomicLong(0L)
		val stopSpinning = AtomicBoolean(false)
		val earlier = multiTrainLoop(END_TIME).inRunsRoot(earlierRoot)
		val spinning = SpinnerStartingMainProcess(earlier, FAIL_AT, logged, stopSpinning)
		earlier.setMainProcess(spinning)
		try {
			get<Main>().runSimulationContext(earlier, null, SIM_RUN_NAME)
			val earlierCount = checkNotNull(readSingle(earlierRoot).capturedFatalSimExceptionCount)
			// The spinner is a thread the run created (as the dispatcher driver and routing threads are): counted.
			assertThat(earlierCount, name = "earlier run: its errorStop and its spinner").isGreaterThanOrEqualTo(2L)

			val later = multiTrainLoop(SHORT_END_TIME).inRunsRoot(laterRoot)
			val loggedBefore = logged.get()
			// The later run's first event waits until the earlier run's thread logged during it.
			val waited = AtomicBoolean(false)
			later.onSimulationEvent {
				if (waited.compareAndSet(false, true)) {
					val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANG_GUARD_SECONDS)
					while (logged.get() < loggedBefore + SPINS_DURING_LATER_RUN && System.nanoTime() < deadline) {
						Thread.sleep(SPIN_MILLIS)
					}
				}
			}
			get<Main>().runSimulationContext(later, null, SIM_RUN_NAME)
			val loggedDuring = logged.get() - loggedBefore

			assertThat(loggedDuring > 0, name = "the earlier run's thread logged during the later run").isEqualTo(true)
			// Exact 0 only because the capture counts the run's own threads (ruling D1).
			assertThat(readSingle(laterRoot).capturedFatalSimExceptionCount, name = "later run").isEqualTo(0L)
		} finally {
			stopSpinning.set(true)
			spinning.spinner.join()
		}
	}

	@Test
	fun `persisting a sim run never throws, so the run's own failure is not masked`() {
		val context = mockk<SimulationContext>()
		every { context.getMetricsServices() } throws IllegalArgumentException("broken metrics")

		assertThat(SimRunPersistence.persist(context, SIM_RUN_NAME), name = "path").isNull()
	}

	@Test
	fun `a sim run with no runs root set writes to the example mode's default folder`() {
		assertThat(SimRunPersistence.runsRootOf(DispatcherRunConfig()), name = "default root")
			.isEqualTo(DefaultRunSnapshotStore.DEFAULT_ROOT.toString())
		assertThat(SimRunPersistence.runsRootOf(DispatcherRunConfig(runsRoot = "build/runs")), name = "set root")
			.isEqualTo("build/runs")
	}

	@Test
	fun `the sim run name is sim- and the file's name with its extension`() {
		assertThat(SimRunPersistence.runName("networks/vyhybna.xml"), name = "run name").isEqualTo("sim-vyhybna.xml")
		assertThat(SimRunPersistence.runName(null), name = "no file").isNull()
	}

	/** Run harness settings whose fake clock jumps while [stuck] spins, so the engine-liveness trigger fires. */
	private fun stallingHarness(stuck: StallingProcessFixture): RunHarnessSettings {
		val fakeNanos = AtomicLong(0L)
		return RunHarnessSettings(
			clock = { fakeNanos.get() },
			ticker = {
				delay(1L)
				if (stuck.stalled) fakeNanos.addAndGet(STEP_NANOS)
			}
		)
	}

	/** Runs [block] with the watchdog grace period property set to [seconds] (Main arms the watchdog from it). */
	private fun <T> withGraceSeconds(
		seconds: String,
		block: () -> T
	): T {
		val property = DispatcherRunConfig.PROP_WATCHDOG_GRACE_SECONDS
		val previous = System.getProperty(property)
		System.setProperty(property, seconds)
		try {
			return block()
		} finally {
			if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
		}
	}

	private fun multiTrainLoop(endTime: String): DefaultSimulationContext {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		// Tracked: a sim run leaves its context open (the caller owns it), so the test closes it (Issue #1625 review).
		return (factory(get<SimulationContextFactory>(), arrayOf("example", example, endTime)) as DefaultSimulationContext)
			.tracked()
	}

	private fun DefaultSimulationContext.inRunsRoot(
		root: Path,
		graceSeconds: Double = DispatcherRunConfig().watchdogGraceSeconds
	): DefaultSimulationContext =
		also {
			it.scope.declare(
				DispatcherRunConfig(runId = RUN_ID, runsRoot = root.toString(), watchdogGraceSeconds = graceSeconds)
			)
			it.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		}

	private fun jsonFiles(root: Path): List<Path> =
		Files.walk(root).use { walk -> walk.filter { it.name.endsWith(".json") }.toList() }

	private fun singleJson(root: Path): Path {
		val files = jsonFiles(root)
		assertThat(files, name = "run JSONs").hasSize(1)
		return files.single()
	}

	private fun readSingle(root: Path): DispatcherRunSnapshot = DefaultRunSnapshotStore(root).readAll(root).single()

	private companion object {
		const val END_TIME = "600"
		const val SHORT_END_TIME = "5"
		const val FAIL_AT = 5.0
		const val RUN_ID = "fatal-record-run"
		const val SIM_RUN_NAME = "sim-vyhybna.xml"
		const val LAYOUT = "src/main/resources/cz/vutbr/fit/interlockSim/resource/vyhybna.xml"
		const val SPIN_MILLIS = 5L
		const val SPINS_DURING_LATER_RUN = 3L
		const val HUGE_GRACE_SECONDS = "1000000000"
		const val SMALL_GRACE_SECONDS = "1"
		const val STEP_NANOS = 10_000_000_000L
		val fatalLogger = KotlinLogging.logger("RunFatalRecordTest")
	}
}
