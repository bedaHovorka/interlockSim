/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.matches
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.di.coreModule
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.persistence.RecordedRun
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import cz.vutbr.fit.interlockSim.util.currentTimeMillisKMP
import cz.vutbr.fit.interlockSim.util.deleteFile
import cz.vutbr.fit.interlockSim.util.directoryExists
import cz.vutbr.fit.interlockSim.util.readTextFile
import cz.vutbr.fit.interlockSim.util.tempDirectory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * `fast-sim example <name> <endTime> --runs-root=<dir>` persists the run JSON of `:core`'s
 * [RunRecordJsonWriter] (Issue #1327, Goal 6). That the JSON is the one the JVM writes for the same run
 * is pinned in `:desktop-ui` (`RunRecordJsonReadBackTest`); the binary's stdout and stderr in
 * `CrossPlatformParityTest`.
 *
 * @since Issue #1327 (Goal 6)
 */
class RunRecordPersistenceTest {
	private companion object {
		const val END_TIME: Long = 600L
		const val RUN_ID = "native-test-run"
		const val TIMESTAMP = "20261122-101500"
		const val FAULT_AT = 5.0
	}

	private var previousLogLevel: Level = KotlinLoggingConfiguration.direct.logLevel
	private val createdPaths = mutableListOf<String>()

	@BeforeTest
	fun setUp() {
		previousLogLevel = KotlinLoggingConfiguration.direct.logLevel
		KotlinLoggingConfiguration.direct.logLevel = Level.WARN
		startKoin { modules(coreModule) }
	}

	@AfterTest
	fun tearDown() {
		stopKoin()
		KotlinLoggingConfiguration.direct.logLevel = previousLogLevel
		createdPaths.reversed().forEach { deleteFile(it) }
		createdPaths.clear()
	}

	// ---- the --runs-root flag ----

	@Test
	fun `the runs root flag is removed from the positional arguments wherever it stands`() {
		val args = arrayOf("--runs-root=/tmp/runs", CMD_EXAMPLE_FOR_TEST, ExampleNames.CERVENY_UJEZD, "600", "--quiet")

		assertThat(filterPositionalArgs(args).toList())
			.containsExactly(CMD_EXAMPLE_FOR_TEST, ExampleNames.CERVENY_UJEZD, "600")
	}

	@Test
	fun `the runs root is the value of the flag`() {
		val args = arrayOf(CMD_EXAMPLE_FOR_TEST, ExampleNames.CERVENY_UJEZD, "600", "--runs-root=/tmp/runs")

		assertThat(parseRunsRoot(args)).isEqualTo("/tmp/runs")
	}

	@Test
	fun `without the flag there is no runs root`() {
		assertThat(parseRunsRoot(arrayOf(CMD_EXAMPLE_FOR_TEST, ExampleNames.CERVENY_UJEZD, "600"))).isNull()
	}

	@Test
	fun `a runs root flag without a directory is an argument error`() {
		assertFailsWith<IllegalArgumentException> { parseRunsRoot(arrayOf("--runs-root=")) }
	}

	@Test
	fun `a bare runs root flag without the equals sign is an argument error`() {
		// "--runs-root <dir>" would leave <dir> among the positional arguments and move them.
		assertFailsWith<IllegalArgumentException> {
			parseRunsRoot(arrayOf(CMD_EXAMPLE_FOR_TEST, ExampleNames.CERVENY_UJEZD, "600", "--runs-root", "/tmp/runs"))
		}
	}

	@Test
	fun `a repeated runs root flag is an argument error`() {
		assertFailsWith<IllegalArgumentException> {
			parseRunsRoot(
				arrayOf(
					CMD_EXAMPLE_FOR_TEST,
					ExampleNames.CERVENY_UJEZD,
					"600",
					"--runs-root=/tmp/runs",
					"--runs-root=/tmp/other"
				)
			)
		}
	}

	// ---- the example name the JSON is filed under ----

	@Test
	fun `every native example is filed under the JVM example it equals`() {
		// The native examples are the synchronous builds; the JVM names without the suffix run the
		// dispatcher-agent stack, so their runs must not pool with native ones (#1327 review round).
		val twins = NativeExampleRegistry.AVAILABLE.associateWith { NativeExampleRegistry.jvmTwinOf(it) }

		assertThat(twins).isEqualTo(
			mapOf(
				ExampleNames.SHUNTING_LOOP to ExampleNames.SHUNTING_LOOP_SYNC,
				ExampleNames.CERVENY_UJEZD to ExampleNames.CERVENY_UJEZD_SYNC
			)
		)
	}

	@Test
	fun `the local timestamp has the file-name format of the JVM store`() {
		assertThat(localTimestamp()).matches(Regex("""\d{8}-\d{6}"""))
	}

	// ---- persisting a native run ----

	@Test
	fun `a native cervenyUjezd run is persisted under the rule-based arm with the writer's JSON`() {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-runs-${currentTimeMillisKMP()}"
		val armDirectory = "$root/rule_based"
		createdPaths += listOf(root, armDirectory)
		NativeExampleRegistry.create(ExampleNames.CERVENY_UJEZD, END_TIME, NativeContextFactory()).use { ctx ->
			ctx.run()

			val outcome =
				RunRecordPersistence(root, ExampleNames.CERVENY_UJEZD, END_TIME)
					.persist(ctx, runId = RUN_ID, timestamp = TIMESTAMP)
			val path = assertIs<PersistOutcome.Written>(outcome, "outcome").path
			createdPaths += path

			assertThat(path).isEqualTo("$armDirectory/$TIMESTAMP-$RUN_ID.json")
			val record = assertNotNull(ctx.getMetricsServices().getRunRecordSource().runRecord(), "run record")
			// Issue #1645: the native run measures the entry attempts per train (keyed T<n>) and the cap hits.
			val attemptKeys = record.entryAttemptsByTrain.keys.toList()
			assertThat(attemptKeys.isNotEmpty(), "entry attempts recorded").isEqualTo(true)
			assertThat(attemptKeys).isEqualTo((1..attemptKeys.size).map { "T$it" })
			assertThat(record.capHits, "cap hits").isEqualTo(emptyList())
			// Issue #1640: the native run builds no capacity per through route, so the record and the JSON hold null.
			assertThat(record.throughRouteCapacityUsed, "through-route capacity").isEqualTo(null)
			val expected =
				RunRecordJsonWriter.snapshotJson(
					// Issue #1641: a native run records the generator traffic of seed 0, as its JVM twin does.
					RecordedRun(
						record,
						RUN_ID,
						ExampleNames.CERVENY_UJEZD_SYNC,
						END_TIME.toDouble(),
						traffic = TrafficIdentity.generator(0L)
					)
				)
			assertThat(readTextFile(path)).isEqualTo(expected)
			// Issue #1625: a native run has no Logback to capture its FATALs: not measured (null), never 0.
			val json = readTextFile(path)
			assertThat(json).contains("\"capturedFatalSimExceptionCount\": null")
			assertThat(json).contains("\"capturedFatalSimExceptionFirstMessage\": null")
			// Issue #1823: a native run has no Java runtime.
			assertThat(json).contains("\"javaRuntimeVersion\": null")
			// Issue #1624: a native run has no routing thread, so no queue depths.
			assertThat(json).contains("\"queueDepthHighDistribution\": null")
			assertThat(json).contains("\"queueDepthLowDistribution\": null")
			assertThat(json).contains("\"queueOldestAgeMax\": null")
		}
	}

	@Test
	fun `a run that a process failure ended is persisted with that failure - Issue 1112`() {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-runs-failed-${currentTimeMillisKMP()}"
		createdPaths += listOf(root, "$root/rule_based")
		val failure = ProcessFailure("T3", "SimulationException", "Fault injected by the test", 12.0)
		NativeExampleRegistry.create(ExampleNames.CERVENY_UJEZD, END_TIME, NativeContextFactory()).use { ctx ->
			ctx.run()

			val outcome =
				RunRecordPersistence(root, ExampleNames.CERVENY_UJEZD, END_TIME)
					.persist(ctx, processFailure = failure, runId = RUN_ID, timestamp = TIMESTAMP)
			val path = assertIs<PersistOutcome.Written>(outcome, "outcome").path
			createdPaths += path

			val record = assertNotNull(ctx.getMetricsServices().getRunRecordSource().runRecord(), "run record")
			val expected =
				RunRecordJsonWriter.snapshotJson(
					RecordedRun(
						record,
						RUN_ID,
						ExampleNames.CERVENY_UJEZD_SYNC,
						END_TIME.toDouble(),
						failure,
						traffic = TrafficIdentity.generator(0L)
					)
				)
			assertThat(readTextFile(path)).isEqualTo(expected)
			val endCause = RunRecordJsonWriter.endCause(RecordedRun(record, RUN_ID, null, END_TIME.toDouble(), failure))
			assertThat(endCause, name = "end cause").isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
		}
	}

	@Test
	fun `persistFailedRun writes a process failure and the retry bound with their causes - Issue 1112`() {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-runs-failed-run-${currentTimeMillisKMP()}"
		createdPaths += listOf(root, "$root/rule_based")
		NativeExampleRegistry.create(ExampleNames.CERVENY_UJEZD, END_TIME, NativeContextFactory()).use { ctx ->
			// A real process failure, so the exception carries the model time of the failure.
			ctx.setMainProcess(FaultStartingMainProcess())
			val processFailed = assertIs<ProcessFailedException>(runCatching { ctx.run() }.exceptionOrNull())
			val persistence = RunRecordPersistence(root, ExampleNames.CERVENY_UJEZD, END_TIME)

			val failedPath = assertIs<PersistOutcome.Written>(persistFailedRun(persistence, ctx, processFailed)).path
			val boundPath =
				assertIs<PersistOutcome.Written>(
					persistFailedRun(persistence, ctx, EngineRetryBoundException(IllegalStateException("bound")))
				).path
			createdPaths += listOf(failedPath, boundPath)

			assertThat(endCauseOf(failedPath), name = "process failure").isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
			assertThat(endCauseOf(boundPath), name = "retry bound").isEqualTo(RunRecordJsonWriter.END_ENGINE_RETRY_BOUND)
			assertThat(persistFailedRun(persistence, ctx, IllegalStateException("other")), name = "other").isNull()
		}
	}

	/** A main process that starts a process failing with the default FATAL fault at [FAULT_AT]. */
	private class FaultStartingMainProcess : LoopProcess() {
		override suspend fun startAction() {
			activate(FaultInjectionProcessFixture(failAt = FAULT_AT))
		}

		override suspend fun iteration() {
			// Nothing to do: the fixture ends the run.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	/** The `endCause` of the pretty-printed run JSON at [path]. */
	private fun endCauseOf(path: String): String? =
		Regex("\"endCause\": \"([A-Z_]+)\"").find(readTextFile(path))?.groupValues?.get(1)

	@Test
	fun `a run that has not ended has no record to persist`() {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-runs-unended-${currentTimeMillisKMP()}"
		NativeExampleRegistry.create(ExampleNames.SHUNTING_LOOP, END_TIME, NativeContextFactory()).use { ctx ->
			val outcome =
				RunRecordPersistence(root, ExampleNames.SHUNTING_LOOP, END_TIME)
					.persist(ctx, runId = RUN_ID, timestamp = TIMESTAMP)

			assertThat(outcome).isEqualTo(PersistOutcome.NoRecord)
		}
	}

	@Test
	fun `an interrupted run is not persisted`() {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-runs-interrupted-${currentTimeMillisKMP()}"
		NativeExampleRegistry.create(ExampleNames.CERVENY_UJEZD, END_TIME, NativeContextFactory()).use { ctx ->
			ctx.run()

			val outcome =
				RunRecordPersistence(root, ExampleNames.CERVENY_UJEZD, END_TIME, interrupted = { true })
					.persist(ctx, runId = RUN_ID, timestamp = TIMESTAMP)

			assertThat(outcome).isEqualTo(PersistOutcome.Interrupted)
			assertThat(directoryExists(root), name = "runs root created").isEqualTo(false)
		}
	}
}

/** The `example` mode token of the CLI, spelled out once for the tests above. */
private const val CMD_EXAMPLE_FOR_TEST = "example"
