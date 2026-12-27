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
import assertk.assertions.contains
import assertk.assertions.containsAtLeast
import assertk.assertions.doesNotContain
import assertk.assertions.endsWith
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.ksimulantenbande.kdisco.Continuous
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Variable
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.applyFailuresByCodeTyped
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.gui.DispatcherControlPanel
import cz.vutbr.fit.interlockSim.gui.MetricsDashboardPanel
import cz.vutbr.fit.interlockSim.gui.SimulationRunWiring
import cz.vutbr.fit.interlockSim.gui.conflict.ConflictResolutionPanel
import cz.vutbr.fit.interlockSim.persistence.RecordedRun
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.persistence.StalledRun
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.stream.Stream

/**
 * The run JSON of `:core`'s [RunRecordJsonWriter] -- the one the native `fast-sim` writes -- is the run
 * JSON the JVM path writes for the same run (Issue #1327, Goal 6).
 *
 * This is the one module that sees both sides: each case runs one example through
 * `Main.runExampleContext` (the `example` mode, which persists through
 * `DispatcherRunSummaries.finishAndPersist` and `DefaultRunSnapshotStore`), then hands the same run's
 * [cz.vutbr.fit.interlockSim.sim.metrics.RunRecord] to the writer. Both files are read back with
 * [DefaultRunSnapshotStore.readAll] and compared whole, except the run id. The wall-clock figures need no
 * exception: both sides take them from the one record. The count maps of the dispatcher figures are
 * compared without their zero entries: the JVM recorder writes every vocabulary key with 0, the writer of
 * a run without a dispatcher agent writes no key, and every reader treats a missing key as 0.
 *
 * A new required snapshot field, or a required key the writer spells differently, makes `readAll` skip the
 * native file (it logs the parse error at WARN), so the case fails on the native file count.
 *
 * The JVM side uses [DispatcherRunConfig.fromProperties] with no system property, so its parameters are
 * the ones a plain JVM run records: the writer's parameters must equal them, or the report would put a
 * native run into another cell.
 *
 * @since Issue #1327 (Goal 6)
 */
@DisplayName("The :core run JSON writer writes the run JSON the JVM path writes for the same run")
class RunRecordJsonReadBackTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** A main process that ends on its first control step, long before the horizon, without a failure. */
	private class AtOnceEndingMainProcess : LoopProcess() {
		override suspend fun iteration() {
			terminate()
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	/** A main process that throws on its second control step (the #1361 (e) fixture). */
	private class FailingMainProcess : LoopProcess() {
		private var steps = 0

		override suspend fun iteration() {
			steps++
			if (steps == 2) error("main process failure injected by the test")
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	/** A main process that starts a process failing with the default FATAL fault at [WORKER_FAIL_AT] (#1112). */
	private class WorkerFailingMainProcess : LoopProcess() {
		override suspend fun startAction() {
			activate(FaultInjectionProcessFixture(failAt = WORKER_FAIL_AT, name = WORKER_NAME))
		}

		override suspend fun iteration() {
			// Nothing to do: the fixture ends the run.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	/**
	 * A main process that the run watchdog's idle-work trigger ends on its second control step (#1485): it calls
	 * the same-thread end the idle-work step calls.
	 */
	private class IdleStoppedMainProcess(
		private val env: SimulationEnvironment
	) : LoopProcess() {
		private var steps = 0

		override suspend fun iteration() {
			steps++
			if (steps == 2) env.endRunByWatchdog(WatchdogStopCause.DISPATCHER_IDLE)
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	/** Activated on every derivative call of [MutatingMotion], far in the future: a state mutation. */
	private class Pinger : Process() {
		override suspend fun actions() {
			// Never runs: the clock does not reach it.
		}
	}

	/** kDisco#85's MUTATION restart pattern: the clock never leaves `t = 0`, the kernel reaches its retry bound. */
	private class MutatingMotion(
		private val x: Variable
	) : Continuous() {
		override fun derivatives() {
			x.rate = 1.0
			Process.activate(Pinger(), delay = FAR_AWAY)
		}
	}

	/** A main process that starts [MutatingMotion] (#1112). */
	private class RetryBoundMainProcess : LoopProcess() {
		private val x = Variable(0.0)

		override suspend fun startAction() {
			x.start()
			MutatingMotion(x).start()
		}

		override suspend fun iteration() {
			// Nothing to do: the motion keeps the kernel restarting.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	@DisplayName("the writer's schema version is the store's current one")
	fun writerSchemaVersionIsCurrent() {
		assertThat(RunRecordJsonWriter.SCHEMA_VERSION, name = "writer schema version")
			.isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
	}

	@Test
	@DisplayName("the writer spells the clean-run keys as the JVM vocabularies do (Issue #1476)")
	fun writerSpellsTheCleanRunKeys() {
		assertThat(RunRecordJsonWriter.AUTHOR_KEYS, name = "authors").isEqualTo(ActionAuthor.entries.map { it.name })
		assertThat(RunRecordJsonWriter.COUNTED_AUTOMATIC_KEYS, name = "counted automatics")
			.isEqualTo(CountedAutomatic.entries.map { it.name })
		assertThat(RunRecordJsonWriter.SILENT_CYCLE_CAUSE_KEYS, name = "silent-cycle causes")
			.isEqualTo(SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).map { it.name })
		assertThat(RunRecordJsonWriter.SOURCE_RULE_BASED).isEqualTo(CommandSourceKind.RULE_BASED.name)
		assertThat(RunRecordJsonWriter.SOURCE_NONE).isEqualTo(CommandSourceKind.NONE.name)
	}

	@ParameterizedTest(name = "{0} for {1} s with main process {2} ends {3} under {4}")
	@MethodSource("cz.vutbr.fit.interlockSim.RunRecordJsonReadBackTest#cases")
	@Tag("integration-test")
	@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the writer's JSON reads back equal to the JVM's`(
		example: String,
		endTime: String,
		mainProcess: MainProcess,
		expectedCause: RunEndCause,
		expectedArm: DispatcherArm,
		@TempDir dir: Path
	) {
		val jvmRoot = dir.resolve("jvm")
		val nativeRoot = dir.resolve("native")
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		val context =
			factory(get<SimulationContextFactory>(), arrayOf("example", example, endTime)) as DefaultSimulationContext
		val config =
			DispatcherRunConfig.fromProperties(
				properties = mapOf(DispatcherRunConfig.PROP_RUN_ID to JVM_RUN_ID)::get
			)
		context.scope.declare(config.copy(runsRoot = jvmRoot.toString()))
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(jvmRoot))
		when (mainProcess) {
			MainProcess.EXAMPLE -> Unit
			MainProcess.ENDS_AT_ONCE -> context.setMainProcess(AtOnceEndingMainProcess())
			MainProcess.FAILS -> context.setMainProcess(FailingMainProcess())
			MainProcess.WORKER_FAILS -> context.setMainProcess(WorkerFailingMainProcess())
			MainProcess.RETRY_BOUND -> context.setMainProcess(RetryBoundMainProcess())
			MainProcess.WATCHDOG_IDLE -> context.setMainProcess(IdleStoppedMainProcess(context))
		}
		val recordSource = context.getMetricsServices().getRunRecordSource()
		// Issue #1641: the traffic the JVM wiring published, which a native run of the same twin records too.
		val traffic = context.scope.publishedOrNull<TrafficIdentity>()

		get<Main>().runExampleContext(context, endTime.toDouble(), example)

		val record = checkNotNull(recordSource.runRecord()) { "run record" }
		// Issue #1625: the JVM measured its FATAL capture in the run; the writer transcribes what it is given (a native
		// run gives null), so the native side is handed the JVM's figures to compare the rest key for key.
		val jvmCapture = DefaultRunSnapshotStore(jvmRoot).readAll(jvmRoot).single()
		val nativePath =
			RunRecordJsonWriter.write(
				nativeRoot.toString(),
				RecordedRun(
					record,
					NATIVE_RUN_ID,
					example,
					endTime.toDouble(),
					processFailure = mainProcess.expectedFailure,
					engineRetryBound = mainProcess == MainProcess.RETRY_BOUND,
					watchdogStop = mainProcess.watchdogStop,
					traffic = traffic,
					capturedFatalSimExceptionCount = jvmCapture.capturedFatalSimExceptionCount,
					capturedFatalSimExceptionFirstMessage = jvmCapture.capturedFatalSimExceptionFirstMessage,
					javaRuntimeVersion = jvmCapture.javaRuntimeVersion
				),
				TIMESTAMP
			)
		// A temporary file next to it, as a writer interrupted before its rename leaves one: readAll skips it.
		Files.writeString(Path.of("$nativePath.tmp"), "{")

		val jvmFiles = DefaultRunSnapshotStore(jvmRoot).readAll(jvmRoot)
		val nativeFiles = DefaultRunSnapshotStore(nativeRoot).readAll(nativeRoot)
		assertThat(jvmFiles, name = "JVM run JSONs").hasSize(1)
		assertThat(nativeFiles, name = "native run JSONs read by readAll").hasSize(1)
		val jvm = jvmFiles.single()
		val native = nativeFiles.single()

		assertThat(jvm.endCause, name = "JVM end cause").isEqualTo(expectedCause)
		assertThat(jvm.processFailure, name = "JVM process failure").isEqualTo(mainProcess.expectedFailure)
		assertThat(jvm.arm, name = "JVM arm").isEqualTo(expectedArm)
		assertThat(jvm.capturedFatalSimExceptionCount, name = "JVM in-run FATAL count, measured").isNotNull()
		assertThat(jvm.javaRuntimeVersion, name = "JVM version").isEqualTo(System.getProperty("java.runtime.version"))
		if (mainProcess.watchdogStop != null) {
			// The run is not clean for the watchdog's own two reasons (a run without a dispatcher has a third).
			assertThat(CleanRunRule.violations(jvm), name = "a watchdog stop is never clean")
				.containsAtLeast(CleanRunRule.Violation.NOT_NATURAL_COMPLETION, CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
		}
		assertThat(native.runId, name = "native run id").isEqualTo(NATIVE_RUN_ID)
		assertThat(
			native.schemaVersion,
			name = "native schema version"
		).isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
		assertThat(comparable(native), name = "native snapshot").isEqualTo(comparable(jvm))
		val jvmFile = Files.walk(jvmRoot).use { files -> files.filter { it.toString().endsWith(".json") }.toList().single() }
		assertThat(
			Path
				.of(nativePath)
				.parent.fileName
				.toString(),
			name = "arm directory"
		).isEqualTo(jvmFile.parent.fileName.toString())
		assertThat(Path.of(nativePath).fileName.toString(), name = "file name").endsWith("-$NATIVE_RUN_ID.json")
		assertOlderSchemasStillDecode(native, dir.resolve("older"))
		assertStaleRefusalsByAuthor(native, dir.resolve("schema20"))
		assertCommandStreamAbsent(native, jvm)
	}

	/**
	 * Issue #1482 (schema 22): a run without the routing thread records no command stream, so the writer and the
	 * JVM recorder both leave the stream, its distributions and its cycle counters absent.
	 */
	private fun assertCommandStreamAbsent(
		native: DispatcherRunSnapshot,
		jvm: DispatcherRunSnapshot
	) {
		for ((side, snapshot) in listOf("native" to native, "JVM" to jvm)) {
			assertThat(snapshot.commandStream, name = "$side commandStream").isNull()
			assertThat(snapshot.drainLagDnDistribution, name = "$side drainLagDnDistribution").isNull()
			assertThat(snapshot.drainLagDoDistribution, name = "$side drainLagDoDistribution").isNull()
			assertThat(snapshot.cyclesStale, name = "$side cyclesStale").isNull()
			assertThat(snapshot.cyclesUndrained, name = "$side cyclesUndrained").isNull()
		}
	}

	/**
	 * Issue #1481 (schema 21): a run without a dispatcher agent refused nothing as stale, so the writer's
	 * `staleRefusalsByAuthor` holds every author at zero; the same run as a schema-20 file, without the key,
	 * still decodes, with the key absent.
	 */
	private fun assertStaleRefusalsByAuthor(
		native: DispatcherRunSnapshot,
		root: Path
	) {
		assertThat(native.staleRefusalsByAuthor, name = "staleRefusalsByAuthor")
			.isEqualTo(ActionAuthor.entries.associate { it.name to 0L })
		DefaultRunSnapshotStore(root).write(
			native.copy(
				schemaVersion = DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_STALE_REFUSALS_BY_AUTHOR - 1,
				staleRefusalsByAuthor = null
			)
		)

		val loaded = DefaultRunSnapshotStore(root).readAll(root).single()

		assertThat(loaded.schemaVersion, name = "schema 20").isEqualTo(20)
		assertThat(loaded.staleRefusalsByAuthor, name = "schema 20 staleRefusalsByAuthor").isNull()
		assertThat(loaded.staleRefusals, name = "schema 20 staleRefusals").isEqualTo(native.staleRefusals)
	}

	/**
	 * Issue #1464: the writer's run, turned back into a schema-13 to 18 file -- without the figures schema 19
	 * added, and with the `"CONDITION_FAILED": 0` every such file carries -- still decodes, and the typed decoder
	 * skips the deleted name. The store writes the absent figures as `null`, which decodes as a missing key does.
	 */
	private fun assertOlderSchemasStillDecode(
		native: DispatcherRunSnapshot,
		olderRoot: Path
	) {
		for (version in OLDER_SCHEMAS) {
			val older =
				native.copy(
					schemaVersion = version,
					applyFailuresByCode = native.applyFailuresByCode + ("CONDITION_FAILED" to 0L),
					denialsByCode = null,
					denialsByClass = null,
					denialsByCodeAndDetail = null,
					commitRefusalsByCode = null,
					staleRefusals = null,
					staleRefusalsByAuthor = null,
					denials = null
				)
			val root = olderRoot.resolve("v$version")
			DefaultRunSnapshotStore(root).write(older)

			val loaded = DefaultRunSnapshotStore(root).readAll(root)

			assertThat(loaded, name = "schema $version files read").hasSize(1)
			assertThat(loaded.single().schemaVersion, name = "schema $version").isEqualTo(version)
			assertThat(loaded.single().applyFailuresByCode, name = "schema $version stored keys")
				.contains("CONDITION_FAILED" to 0L)
			assertThat(
				loaded
					.single()
					.applyFailuresByCodeTyped()
					.keys
					.map { it.name },
				name = "schema $version keys"
			).doesNotContain("CONDITION_FAILED")
			assertThat(loaded.single().denials, name = "schema $version denials").isNull()
		}
	}

	@ParameterizedTest(name = "{0}: the minimal run JSON of an engine stall reads back equal (arm {1})")
	@MethodSource("cz.vutbr.fit.interlockSim.RunRecordJsonReadBackTest#stalledCases")
	@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the writer's minimal engine-stall JSON reads back equal to the JVM's`(
		example: String,
		expectedArm: DispatcherArm,
		@TempDir dir: Path
	) {
		val jvmRoot = dir.resolve("jvm")
		val nativeRoot = dir.resolve("native")
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		val context =
			factory(get<SimulationContextFactory>(), arrayOf("example", example, "600")) as DefaultSimulationContext
		val config =
			DispatcherRunConfig.fromProperties(
				properties = mapOf(DispatcherRunConfig.PROP_RUN_ID to JVM_RUN_ID)::get
			)
		context.scope.declare(config.copy(runsRoot = jvmRoot.toString()))
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(jvmRoot))
		val metrics = context.getMetricsServices().getMetricsCollectionService()

		// What the guard's sink does at grace expiry, on each side (Issue #1485): no run end, no run record.
		DispatcherRunSummaries.persistEngineStall(context.scope, STALLED_AT, example)
		RunRecordJsonWriter.writeEngineStalled(
			nativeRoot.toString(),
			StalledRun(
				NATIVE_RUN_ID,
				example,
				STALLED_AT,
				metrics.latestSnapshot(),
				metrics.capacityShownToDispatcher(),
				context.scope.publishedOrNull<TrafficIdentity>(),
				javaRuntimeVersion = System.getProperty("java.runtime.version")
			),
			TIMESTAMP
		)
		context.close()

		val jvm = DefaultRunSnapshotStore(jvmRoot).readAll(jvmRoot).single()
		val native = DefaultRunSnapshotStore(nativeRoot).readAll(nativeRoot).single()
		assertThat(jvm.endCause, name = "JVM end cause").isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(jvm.arm, name = "JVM arm").isEqualTo(expectedArm)
		assertThat(jvm.railwayOutcome.endTime, name = "JVM end time").isEqualTo(STALLED_AT)
		assertThat(CleanRunRule.violations(jvm), name = "an engine stall is never clean")
			.containsAtLeast(CleanRunRule.Violation.NOT_NATURAL_COMPLETION, CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
		assertThat(comparable(native), name = "native minimal snapshot").isEqualTo(comparable(jvm))
	}

	@ParameterizedTest(name = "{0}: the GUI's finishRun of an abandoned run writes what the example sink writes (arm {1})")
	@MethodSource("cz.vutbr.fit.interlockSim.RunRecordJsonReadBackTest#stalledCases")
	@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the GUI's abandoned run records the stall time like the example sink`(
		example: String,
		expectedArm: DispatcherArm,
		@TempDir dir: Path
	) {
		val exampleRoot = dir.resolve("example")
		val guiRoot = dir.resolve("gui")

		fun stalledContext(root: Path): DefaultSimulationContext {
			val context =
				checkNotNull(get<ExampleRegistry>().examples[example])(
					get<SimulationContextFactory>(),
					arrayOf("example", example, "600")
				) as DefaultSimulationContext
			val config =
				DispatcherRunConfig.fromProperties(
					properties = mapOf(DispatcherRunConfig.PROP_RUN_ID to JVM_RUN_ID)::get
				)
			context.scope.declare(config.copy(runsRoot = root.toString()))
			context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
			return context
		}
		val exampleContext = stalledContext(exampleRoot)
		val guiContext = stalledContext(guiRoot)
		val wiring = SimulationRunWiring(DispatcherControlPanel(), MetricsDashboardPanel(), ConflictResolutionPanel(), null)
		try {
			DispatcherRunSummaries.persistEngineStall(exampleContext.scope, STALLED_AT, example)

			wiring.stageRunName(example)
			wiring.onRunning(guiContext, null)
			val ended = wiring.finishRun(RunEndCause.ENGINE_STALLED, null, STALLED_AT)
			// A second write for the same recorder is deduplicated: one file per run.
			DispatcherRunSummaries.persistEngineStall(guiContext.scope, STALLED_AT, example)

			assertThat(ended, name = "the cause finishRun reports").isEqualTo(RunEndCause.ENGINE_STALLED)
		} finally {
			wiring.stopDashboard(manual = false)
			exampleContext.close()
			guiContext.close()
		}
		val viaExample = DefaultRunSnapshotStore(exampleRoot).readAll(exampleRoot).single()
		val viaGui = DefaultRunSnapshotStore(guiRoot).readAll(guiRoot).single()
		assertThat(viaGui.endCause).isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(viaGui.arm).isEqualTo(expectedArm)
		assertThat(viaGui.railwayOutcome.endTime, name = "GUI end time").isEqualTo(STALLED_AT)
		assertThat(viaGui.example).isEqualTo(example)
		assertThat(comparable(viaGui), name = "GUI snapshot").isEqualTo(comparable(viaExample))
		assertThat(
			Files.walk(guiRoot).use { files -> files.filter { Files.isRegularFile(it) }.count() },
			name = "files in the GUI runs root"
		).isEqualTo(1L)
	}

	/** [snapshot] without its run id and without the zero entries of its count maps. */
	private fun comparable(snapshot: DispatcherRunSnapshot): DispatcherRunSnapshot =
		snapshot.copy(
			runId = "",
			ticksByOutcome = snapshot.ticksByOutcome.withoutZeros(),
			timeoutNoOpByCause = snapshot.timeoutNoOpByCause.withoutZeros(),
			emittedByActionType = snapshot.emittedByActionType.withoutZeros(),
			rejectionsByCode = snapshot.rejectionsByCode.withoutZeros(),
			applyFailuresByCode = snapshot.applyFailuresByCode.withoutZeros(),
			actionsByAuthor = snapshot.actionsByAuthor.withoutZeros()
		)

	private fun Map<String, Long>.withoutZeros(): Map<String, Long> = filterValues { it != 0L }

	/**
	 * Which main process the case runs.
	 *
	 * @property expectedFailure The process failure the run records (#1112), `null` for a run without one.
	 * @property watchdogStop The run watchdog's cause that ends the run (#1485), `null` for a run without one.
	 */
	enum class MainProcess(
		val expectedFailure: ProcessFailure? = null,
		val watchdogStop: WatchdogStopCause? = null
	) {
		/** The example's own main process. */
		EXAMPLE,

		/** [AtOnceEndingMainProcess]: the run ends short of its horizon without a failure. */
		ENDS_AT_ONCE,

		/** [FailingMainProcess]: the main process dies (#1361 (e)); its `toString()` is the identity one. */
		FAILS(
			ProcessFailure(
				"FailingMainProcess",
				"IllegalStateException",
				"main process failure injected by the test",
				MAIN_FAIL_AT
			)
		),

		/** [WorkerFailingMainProcess]: a non-main process dies of the default FATAL fault (#1112). */
		WORKER_FAILS(
			ProcessFailure(
				"FaultInjectionProcessFixture($WORKER_NAME, failAt=$WORKER_FAIL_AT)",
				"SimulationException",
				"Fault injected into process $WORKER_NAME",
				WORKER_FAIL_AT
			)
		),

		/** [RetryBoundMainProcess]: the kernel reaches its integration retry bound (#1112, kDisco#85). */
		RETRY_BOUND,

		/** [IdleStoppedMainProcess]: the run watchdog's idle-work trigger ends the run (#1485). */
		WATCHDOG_IDLE(watchdogStop = WatchdogStopCause.DISPATCHER_IDLE)
	}

	companion object {
		private const val JVM_RUN_ID = "jvm-run"
		private const val NATIVE_RUN_ID = "native-run"
		private const val TIMESTAMP = "20261122-101500"
		private const val MAIN_FAIL_AT = 1.0
		private const val WORKER_FAIL_AT = 7.0
		private const val WORKER_NAME = "read-back-fault"
		private const val FAR_AWAY = 1.0e9

		/** The schemas whose files carry `CONDITION_FAILED` and none of the schema-19 keys (Issue #1464). */
		private val OLDER_SCHEMAS = 13..18

		/**
		 * `cervenyUjezdSync` is the JVM twin of the native `cervenyUjezd` (both built with
		 * `wireSynchronousDispatcher`), and the native binary files its runs under that name, so both sides
		 * write the same `example`. `multiTrainLoop` wires no dispatcher. A 20 s horizon lets trains in but
		 * none out (starved); a main process that ends at once stops the run short of its horizon; the
		 * failing main process dies (#1361 (e)); a non-main process dies, or the kernel reaches its retry bound
		 * (#1112); the run watchdog's idle-work trigger ends the run, which is written and not clean (#1485).
		 */
		private const val STALLED_AT = 42.0

		/** A run with the synchronous rule-based dispatcher and one with none (Issue #1485). */
		@JvmStatic
		fun stalledCases(): Stream<Arguments> =
			Stream.of(
				Arguments.of(ExampleNames.CERVENY_UJEZD_SYNC, DispatcherArm.RULE_BASED),
				Arguments.of(ExampleNames.MULTI_TRAIN_LOOP, DispatcherArm.NO_DISPATCHER)
			)

		@JvmStatic
		fun cases(): Stream<Arguments> =
			Stream.of(
				Arguments.of(
					ExampleNames.CERVENY_UJEZD_SYNC,
					"600",
					MainProcess.EXAMPLE,
					RunEndCause.NATURAL_COMPLETION,
					DispatcherArm.RULE_BASED
				),
				Arguments.of(
					ExampleNames.CERVENY_UJEZD_SYNC,
					"20",
					MainProcess.EXAMPLE,
					RunEndCause.STARVED,
					DispatcherArm.RULE_BASED
				),
				Arguments.of(
					ExampleNames.MULTI_TRAIN_LOOP,
					"600",
					MainProcess.EXAMPLE,
					RunEndCause.NATURAL_COMPLETION,
					DispatcherArm.NO_DISPATCHER
				),
				Arguments.of(
					ExampleNames.MULTI_TRAIN_LOOP,
					"600",
					MainProcess.ENDS_AT_ONCE,
					RunEndCause.TERMINATED_EARLY,
					DispatcherArm.NO_DISPATCHER
				),
				Arguments.of(
					ExampleNames.MULTI_TRAIN_LOOP,
					"600",
					MainProcess.FAILS,
					RunEndCause.PROCESS_FAILED,
					DispatcherArm.NO_DISPATCHER
				),
				Arguments.of(
					ExampleNames.MULTI_TRAIN_LOOP,
					"600",
					MainProcess.WORKER_FAILS,
					RunEndCause.PROCESS_FAILED,
					DispatcherArm.NO_DISPATCHER
				),
				Arguments.of(
					ExampleNames.MULTI_TRAIN_LOOP,
					"600",
					MainProcess.RETRY_BOUND,
					RunEndCause.ENGINE_RETRY_BOUND,
					DispatcherArm.NO_DISPATCHER
				),
				Arguments.of(
					ExampleNames.MULTI_TRAIN_LOOP,
					"600",
					MainProcess.WATCHDOG_IDLE,
					RunEndCause.DISPATCHER_IDLE,
					DispatcherArm.NO_DISPATCHER
				)
			)
	}
}
