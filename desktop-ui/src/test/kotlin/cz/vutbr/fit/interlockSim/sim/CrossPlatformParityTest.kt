/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Cross-platform parity test: launches JVM JAR and native binary as separate
 * processes and compares structural invariants of their text output (Issue #439).
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.stream.Stream

/**
 * ProcessBuilder-based cross-platform parity test that launches both the JVM shadow JAR
 * and the native linuxX64 binary as external processes, captures their stdout/stderr,
 * and compares structural invariants side-by-side.
 *
 * This test complements the in-process parity tests:
 * - [JvmParityReferenceTest] (in `:core` jvmTest) — JVM in-process invariant checks
 * - `NativeJvmParityTest` (in `:fast-sim` linuxX64Test) — Native in-process invariant checks
 *
 * Unlike those tests, this one verifies that the **CLI entry points** of both platforms
 * produce structurally equivalent text output when invoked as real processes.
 *
 * **Prerequisites** (both artifacts must be built before running):
 * ```
 * ./gradlew :desktop-ui:shadowJar :fast-sim:linkReleaseExecutableLinuxX64
 * ```
 *
 * If artifacts are missing, the test is skipped via [assumeTrue], or fails when the environment variable
 * [REQUIRE_ARTIFACTS] is `true`. In CI it skips in the job `build` and runs, with that variable, in the job `fast-sim`,
 * the only one that has both artifacts (Issue #1926).
 *
 * **Structural invariants compared:**
 * 1. Both processes exit with code 0
 * 2. Both produce non-empty event lines (format: `t=<time> [TYPE] ...`)
 * 3. Both produce a summary line (format: `--- Simulation complete: N trains, ...`)
 * 4. Timestamps are chronologically ordered in both outputs
 * 5. Both summaries mention trains
 * 6. Event counts and summary train counts are exactly equal across platforms
 *
 * Exact equality is asserted because kDisco's `Random.exp()`/`.normal()` are
 * bit-identical across JVM and native since bedaHovorka/kdisco#69 was fixed
 * (pure-Kotlin fdlibm `PortableMath` replacing platform `kotlin.math.ln`/`exp`).
 *
 * @since Issue #439 (ProcessBuilder-based cross-platform parity)
 * @see JvmParityReferenceTest
 */
@Tag("integration-test")
@DisplayName("Cross-Platform Parity Tests (Issue #439)")
class CrossPlatformParityTest {
	companion object {
		private const val TIMEOUT_SECONDS = 120L

		/** Environment variable: `true` turns the skip of a run without the artifacts into a failure. */
		private const val REQUIRE_ARTIFACTS = "INTERLOCKSIM_REQUIRE_PARITY_ARTIFACTS"

		/**
		 * Paths relative to the Gradle test working directory (`desktop-ui/`).
		 * Gradle's test task sets workingDir to the subproject directory.
		 * - JAR: `desktop-ui/build/libs/interlockSim.jar` → `build/libs/interlockSim.jar`
		 * - Native: `fast-sim/build/bin/...` → `../fast-sim/build/bin/...`
		 */
		private val JAR_PATH = File("build/libs/interlockSim.jar")
		private val NATIVE_PATH = File("../fast-sim/build/bin/linuxX64/releaseExecutable/fast-sim.kexe")

		/** The Java that runs this test: a `java` from the `PATH` can be too old for the class files of the jar. */
		private val JAVA = File(System.getProperty("java.home"), "bin/java").path

		/**
		 * Anchored to line start so that logger lines whose text merely contains
		 * `t=<digits>` mid-line (e.g. `endTime=60`) are not miscounted as events.
		 */
		private val timestampRegex = Regex("""^\s*t=([\d.]+)\s+""")
		private val summaryTrainCountRegex = Regex("""Simulation complete: (\d+) trains""")

		/** The wall seconds at the end of the summary line (`TextReporter.printSummary`). */
		private val summaryWallTimeRegex = Regex(""", [\d.]+s wall ---$""")

		/** The two (JVM twin, native example) rows — see the parity test's KDoc for the pairing. */
		@JvmStatic
		fun parityPairs(): Stream<Arguments> =
			Stream.of(
				Arguments.of(ExampleNames.SHUNTING_LOOP_SYNC, ExampleNames.SHUNTING_LOOP),
				Arguments.of(ExampleNames.CERVENY_UJEZD_SYNC, ExampleNames.CERVENY_UJEZD)
			)
	}

	data class ProcessResult(
		val exitCode: Int,
		val stdout: String,
		val stderr: String
	)

	/**
	 * Launches a process with the given command, captures stdout and stderr in
	 * separate threads (to avoid ProcessBuilder deadlock), and enforces a timeout.
	 *
	 * @throws AssertionError if the process does not complete within [TIMEOUT_SECONDS]
	 */
	private fun runProcess(command: List<String>): ProcessResult {
		val process =
			ProcessBuilder(command)
				.redirectErrorStream(false)
				.start()

		var stdout = ""
		var stderr = ""
		val stdoutReader = Thread { stdout = process.inputStream.bufferedReader().readText() }.apply { isDaemon = true }
		val stderrReader = Thread { stderr = process.errorStream.bufferedReader().readText() }.apply { isDaemon = true }
		stdoutReader.start()
		stderrReader.start()

		val completed = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
		if (!completed) {
			process.destroyForcibly()
			stdoutReader.join(5000)
			stderrReader.join(5000)
			throw AssertionError(
				"Process timed out after ${TIMEOUT_SECONDS}s: ${command.joinToString(" ")}\nstderr: $stderr"
			)
		}
		stdoutReader.join()
		stderrReader.join()
		return ProcessResult(process.exitValue(), stdout, stderr)
	}

	/** Extracts event lines (those containing `t=<number>`) from process stdout. */
	private fun parseEvents(output: String): List<String> = output.lines().filter { timestampRegex.containsMatchIn(it) }

	/** Extracts the last summary line (starting with `---`) from process stdout. */
	private fun parseSummary(output: String): String? = output.lines().lastOrNull { it.startsWith("---") }

	/** Extracts numeric timestamp values from event lines. */
	private fun parseTimestamps(events: List<String>): List<Double> =
		events.mapNotNull {
			timestampRegex
				.find(it)
				?.groupValues
				?.get(1)
				?.toDouble()
		}

	/** Builds a side-by-side diagnostic string for assertion failure messages. */
	private fun diagnostics(
		jvmResult: ProcessResult,
		nativeResult: ProcessResult
	): String =
		buildString {
			appendLine("=== JVM (exit=${jvmResult.exitCode}) ===")
			appendLine("STDOUT:\n${jvmResult.stdout}")
			if (jvmResult.stderr.isNotBlank()) appendLine("STDERR:\n${jvmResult.stderr}")
			appendLine("=== Native (exit=${nativeResult.exitCode}) ===")
			appendLine("STDOUT:\n${nativeResult.stdout}")
			if (nativeResult.stderr.isNotBlank()) appendLine("STDERR:\n${nativeResult.stderr}")
		}

	/**
	 * Skips the test (assumeTrue) when the parity artifacts — JVM JAR and native binary — are absent; fails it
	 * instead when [REQUIRE_ARTIFACTS] is `true`.
	 */
	private fun assumeParityArtifacts() {
		if (System.getenv(REQUIRE_ARTIFACTS) == "true") {
			assertThat(JAR_PATH.exists(), name = "JVM JAR at ${JAR_PATH.absolutePath}").isTrue()
			assertThat(NATIVE_PATH.exists(), name = "native binary at ${NATIVE_PATH.absolutePath}").isTrue()
		}
		assumeTrue(JAR_PATH.exists()) {
			"JVM JAR not found at ${JAR_PATH.absolutePath} — run ./gradlew :desktop-ui:shadowJar first"
		}
		assumeTrue(NATIVE_PATH.exists()) {
			"Native binary not found at ${NATIVE_PATH.absolutePath} — " +
				"run ./gradlew :fast-sim:linkReleaseExecutableLinuxX64 first"
		}
	}

	/**
	 * One parity pair per station, both rows driven by this one test (PR #1282 review round).
	 *
	 * Each pair's JVM side is the synchronous `*Sync` twin and the native side the plain example
	 * name, because the JVM console `shuntingLoop` (Issue #733) and `cervenyUjezd` (Issue #1276)
	 * examples run the dispatcher-agent stack, whose wiring does not exist on the native target;
	 * the pairs compare the SAME `wireSynchronousDispatcher` construction on both sides, which is
	 * what makes the exact-equality invariants below meaningful.
	 *
	 * The station row keeps the SP3 exact-equality claim alive on the bigger topology after the
	 * rewire (Issues #1163/#1164 + PR #1267 review): 32 blocks, a switch-driven throat, generated
	 * trains — not vyhybna's tiny graph alone.
	 */
	@ParameterizedTest(name = "JVM and native produce structurally equivalent {0} output")
	@MethodSource("cz.vutbr.fit.interlockSim.sim.CrossPlatformParityTest#parityPairs")
	@Timeout(value = 300, unit = TimeUnit.SECONDS)
	fun `JVM and native produce structurally equivalent output`(
		jvmExampleName: String,
		nativeExampleName: String
	) {
		assumeParityArtifacts()

		// seed 0, no maxTrains: the constructions are identical on both sides of the pair.
		val jvmResult =
			runProcess(
				listOf(JAVA, "-jar", JAR_PATH.absolutePath, "example", jvmExampleName, "60")
			)
		val nativeResult =
			runProcess(
				listOf(NATIVE_PATH.absolutePath, "example", nativeExampleName, "60")
			)

		assertStructuralParity(jvmResult, nativeResult)
	}

	/**
	 * The structural invariants compared for every parity-run pair (class KDoc, invariants 1-6):
	 * exit code 0, non-empty event lines, a summary line, chronological timestamps, a train count
	 * in the summary, and exact cross-platform event-count + summary-train-count equality.
	 */
	private fun assertStructuralParity(
		jvmResult: ProcessResult,
		nativeResult: ProcessResult
	) {
		val diag = diagnostics(jvmResult, nativeResult)
		// Invariant 1: Both should exit 0
		assertThat(jvmResult.exitCode, name = "JVM exit code\n$diag").isEqualTo(0)
		assertThat(nativeResult.exitCode, name = "Native exit code\n$diag").isEqualTo(0)

		val jvmEvents = parseEvents(jvmResult.stdout)
		val nativeEvents = parseEvents(nativeResult.stdout)
		val jvmSummary = parseSummary(jvmResult.stdout)
		val nativeSummary = parseSummary(nativeResult.stdout)

		// Invariant 2: Both have events
		assertThat(jvmEvents, name = "JVM events\n$diag").isNotEmpty()
		assertThat(nativeEvents, name = "Native events\n$diag").isNotEmpty()

		// Invariant 3: Both have summaries
		assertThat(jvmSummary, name = "JVM summary\n$diag").isNotNull()
		assertThat(nativeSummary, name = "Native summary\n$diag").isNotNull()

		// Invariant 4: Timestamps are chronological in both
		val jvmTs = parseTimestamps(jvmEvents)
		val nativeTs = parseTimestamps(nativeEvents)
		assertThat(jvmTs, name = "JVM timestamps\n$diag").isNotEmpty()
		assertThat(nativeTs, name = "Native timestamps\n$diag").isNotEmpty()
		for (i in 1 until jvmTs.size) {
			assertThat(
				jvmTs[i] >= jvmTs[i - 1],
				name = "JVM chronological at $i: ${jvmTs[i]} >= ${jvmTs[i - 1]}"
			).isTrue()
		}
		for (i in 1 until nativeTs.size) {
			assertThat(
				nativeTs[i] >= nativeTs[i - 1],
				name = "Native chronological at $i: ${nativeTs[i]} >= ${nativeTs[i - 1]}"
			).isTrue()
		}

		// Invariant 5: Both mention trains in summary
		assertThat(jvmSummary!!.contains("trains"), name = "JVM summary mentions trains").isTrue()
		assertThat(nativeSummary!!.contains("trains"), name = "Native summary mentions trains").isTrue()

		// Invariant 6: Exact cross-platform equality. Since kDisco's Random.exp()/normal()
		// became bit-identical across platforms (bedaHovorka/kdisco#69, fixed via
		// pure-Kotlin fdlibm PortableMath), the same seed must produce the same event
		// count and the same summary train count on JVM and native.
		assertThat(
			nativeEvents.size,
			name = "Event count (JVM=${jvmEvents.size}, Native=${nativeEvents.size})\n$diag"
		).isEqualTo(jvmEvents.size)

		val jvmTrains =
			summaryTrainCountRegex
				.find(jvmSummary)
				?.groupValues
				?.get(1)
				?.toInt()
		val nativeTrains =
			summaryTrainCountRegex
				.find(nativeSummary)
				?.groupValues
				?.get(1)
				?.toInt()
		assertThat(jvmTrains, name = "JVM summary train count\n$diag").isNotNull()
		assertThat(nativeTrains, name = "Native summary train count (JVM=$jvmTrains)\n$diag")
			.isEqualTo(jvmTrains)
	}

	/**
	 * Issue #1327 (Goal 6): with `--runs-root=<dir>` the native binary writes the run JSON the JVM writes
	 * for the same run, and prints the written path on stderr; its stdout stays what it is without the flag.
	 *
	 * The JVM twin `cervenyUjezdSync` runs with `-Dinterlocksim.dispatcher.runsRoot`, the native
	 * `cervenyUjezd` with the flag; the native binary files its run under the twin's name, so the two
	 * runs land in the same report cell. Both files are read with [DefaultRunSnapshotStore.readAll] and
	 * compared without the run id and the wall-clock figures (two processes), and without the zero entries of the dispatcher count maps (the JVM recorder writes
	 * every vocabulary key with 0; the `:core` writer writes none). Everything else, the parameters
	 * included, must be equal, or the report would file the native run in another cell.
	 *
	 * stdout is compared with and without the flag after dropping the performance row, whose wall time
	 * differs from one process to the next.
	 */
	@Test
	@DisplayName("the stdout comparison ignores the wall time of the performance row and of the summary line")
	fun stdoutComparisonIgnoresWallTime() {
		val fast =
			"t=1.0 Train T1 entered\nPerformance: 0.0s wall\n" +
				"--- Simulation complete: 1 trains, 56.4s sim time, 0.0s wall ---"
		val slow =
			"t=1.0 Train T1 entered\nPerformance: 0.4s wall\n" +
				"--- Simulation complete: 1 trains, 56.4s sim time, 0.1s wall ---"

		assertThat(withoutWallTime(slow)).isEqualTo(withoutWallTime(fast))
	}

	@Test
	@Timeout(value = 300, unit = TimeUnit.SECONDS)
	fun `native --runs-root writes the run JSON the JVM writes and keeps stdout unchanged`(
		@TempDir dir: Path
	) {
		assumeParityArtifacts()
		val jvmRoot = dir.resolve("jvm")
		val nativeRoot = dir.resolve("native")

		val jvmResult =
			runProcess(
				listOf(
					JAVA,
					"-D${DispatcherRunConfig.PROP_RUNS_ROOT}=$jvmRoot",
					"-jar",
					JAR_PATH.absolutePath,
					"example",
					ExampleNames.CERVENY_UJEZD_SYNC,
					"60"
				)
			)
		val withFlag =
			runProcess(
				listOf(NATIVE_PATH.absolutePath, "example", ExampleNames.CERVENY_UJEZD, "60", "--runs-root=$nativeRoot")
			)
		val withoutFlag = runProcess(listOf(NATIVE_PATH.absolutePath, "example", ExampleNames.CERVENY_UJEZD, "60"))
		val diag = diagnostics(jvmResult, withFlag)

		assertThat(jvmResult.exitCode, name = "JVM exit code\n$diag").isEqualTo(0)
		assertThat(withFlag.exitCode, name = "Native exit code with the flag\n$diag").isEqualTo(0)
		assertThat(withoutFlag.exitCode, name = "Native exit code without the flag").isEqualTo(0)
		assertThat(withoutWallTime(withFlag.stdout), name = "native stdout with the flag")
			.isEqualTo(withoutWallTime(withoutFlag.stdout))
		assertThat(withoutFlag.stderr, name = "native stderr without the flag").isEqualTo("")

		val jvmSnapshots = DefaultRunSnapshotStore(jvmRoot).readAll(jvmRoot)
		val nativeSnapshots = DefaultRunSnapshotStore(nativeRoot).readAll(nativeRoot)
		assertThat(jvmSnapshots.size, name = "JVM run JSONs\n$diag").isEqualTo(1)
		assertThat(nativeSnapshots.size, name = "native run JSONs\n$diag").isEqualTo(1)
		val written =
			nativeRoot.toFile().walk().single { it.isFile && it.name.endsWith(".json") }
		assertThat(withFlag.stderr.trim(), name = "native stderr with the flag")
			.isEqualTo("Run record written: ${written.path}")
		val native = nativeSnapshots.single()
		assertThat(native.example, name = "native example").isEqualTo(ExampleNames.CERVENY_UJEZD_SYNC)
		assertThat(native.schemaVersion, name = "native schema version")
			.isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
		assertThat(comparable(native), name = "native run JSON").isEqualTo(comparable(jvmSnapshots.single()))
		// Issue #1625: the JVM measured its in-run FATAL count, the native run did not (null, never 0).
		assertThat(jvmSnapshots.single().capturedFatalSimExceptionCount, name = "JVM FATAL count").isEqualTo(0L)
		assertThat(native.capturedFatalSimExceptionCount, name = "native FATAL count").isNull()
		// Issue #1823: the JVM run names its Java runtime, the native run has none.
		assertThat(jvmSnapshots.single().javaRuntimeVersion.orEmpty(), name = "JVM runtime version").isNotEmpty()
		assertThat(native.javaRuntimeVersion, name = "native runtime version").isNull()
	}

	/**
	 * [output] without the wall time, which differs between two processes: the performance row is dropped,
	 * and the wall seconds of the `--- Simulation complete: …` summary line are masked (`0.0s` vs `0.1s`
	 * on a loaded machine).
	 */
	private fun withoutWallTime(output: String): String =
		output
			.lines()
			.filterNot { it.startsWith("Performance: ") }
			.joinToString("\n") { it.replace(summaryWallTimeRegex, ", <wall>s wall ---") }

	/** [snapshot] without what two different processes of one run cannot share (see the test above). */
	private fun comparable(snapshot: DispatcherRunSnapshot): DispatcherRunSnapshot =
		snapshot.copy(
			runId = "",
			processWallSeconds = null,
			ticksByOutcome = snapshot.ticksByOutcome.filterValues { it != 0L },
			timeoutNoOpByCause = snapshot.timeoutNoOpByCause.filterValues { it != 0L },
			emittedByActionType = snapshot.emittedByActionType.filterValues { it != 0L },
			rejectionsByCode = snapshot.rejectionsByCode.filterValues { it != 0L },
			applyFailuresByCode = snapshot.applyFailuresByCode.filterValues { it != 0L },
			actionsByAuthor = snapshot.actionsByAuthor.filterValues { it != 0L },
			railwayOutcome = snapshot.railwayOutcome.copy(wallSeconds = null, realTimeRatio = null),
			// Issue #1625: only the JVM counts its FATALs in the run; the native run writes them as not measured.
			capturedFatalSimExceptionCount = null,
			capturedFatalSimExceptionFirstMessage = null,
			// Issue #1823: a native run has no Java runtime.
			javaRuntimeVersion = null
		)
}
