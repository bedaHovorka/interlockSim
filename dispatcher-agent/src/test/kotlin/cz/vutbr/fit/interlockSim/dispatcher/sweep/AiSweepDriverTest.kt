/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.sweep

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.ParameterSweepCellKey
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.PathSeparatorChangeException
import cz.vutbr.fit.interlockSim.exceptions.TrackOperationException
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.core.StaticTrack
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Unit tests for [AiSweepDriver] (SP2c.24, Issue #847).
 *
 * No JVM is forked and no Ollama is contacted: the [SweepProcessRunner] seam is substituted, and
 * a fake "child" writes a snapshot exactly as a real run would. The properties under test —
 * resumption, timeout accounting, and never losing a failed run — are the ones an unattended
 * multi-hour sweep depends on and the ones that are impossible to check by running it once.
 *
 * @since Issue #847 (SP2c.24 — headless N-run sweep driver and parameter grid)
 */
@DisplayName("SP2c.24 — AiSweepDriver: resumption, timeout accounting, progress (#847)")
class AiSweepDriverTest {
	@TempDir
	lateinit var outputRoot: Path

	private val mainClass = "cz.vutbr.fit.interlockSim.MainKt"

	private fun grid(
		repeat: Int = 2,
		temperatures: List<Double> = listOf(0.28),
		examples: List<String>? = null
	): SweepGrid =
		SweepGrid(
			endTimeSeconds = 60,
			repeat = repeat,
			perRunTimeoutSeconds = 30,
			axes =
				examples?.let { SweepAxes(example = it, temperature = temperatures) }
					?: SweepAxes(temperature = temperatures)
		)

	/** Records every launch and writes a snapshot for the run id it was given, like a real child. */
	private inner class RecordingRunner(
		private val behaviour: (SweepProcessRequest) -> SweepProcessResult = {
			SweepProcessResult(exitCode = 0, timedOut = false)
		},
		private val writesSnapshot: Boolean = true
	) : SweepProcessRunner {
		val launched = mutableListOf<SweepProcessRequest>()

		override fun run(request: SweepProcessRequest): SweepProcessResult {
			launched += request
			val result = behaviour(request)
			if (writesSnapshot && result.exitCode == 0 && !result.timedOut) {
				val runId = request.systemProperties.getValue("interlocksim.dispatcher.runId")
				DefaultRunSnapshotStore(outputRoot).write(
					abortedSnapshot(
						runId,
						DispatcherArm.LLM_TOOL_CALLING,
						SweepAxes().cells().single().runParameters(),
						RunEndCause.NATURAL_COMPLETION,
						example = request.exampleName
					).copy(completedNaturally = true)
				)
			}
			return result
		}
	}

	private fun driverWith(runner: SweepProcessRunner) =
		AiSweepDriver(store = DefaultRunSnapshotStore(outputRoot), processRunner = runner, preflight = { null })

	@Test
	fun `a dry run enumerates every run and launches nothing`() {
		val runner = RecordingRunner()
		val summary = driverWith(runner).run(grid(repeat = 3), outputRoot, mainClass, dryRun = true)

		assertThat(summary.planned).isEqualTo(3)
		assertThat(runner.launched).isEmpty()
	}

	@Test
	fun `every planned run is launched once and counted as completed`() {
		val runner = RecordingRunner()
		val summary = driverWith(runner).run(grid(repeat = 2), outputRoot, mainClass)

		assertThat(runner.launched).hasSize(2)
		assertThat(summary.completed).isEqualTo(2)
		assertThat(summary.skipped).isEqualTo(0)
	}

	@Test
	@DisplayName("re-invoking after an interrupt skips the runs already on disk")
	fun resumesInsteadOfRestarting() {
		// The property the whole design turns on: a ten-run local-LLM sweep takes hours and will
		// be interrupted, and restarting from zero each time makes it unfinishable.
		driverWith(RecordingRunner()).run(grid(repeat = 3), outputRoot, mainClass)

		val secondRunner = RecordingRunner()
		val summary = driverWith(secondRunner).run(grid(repeat = 3), outputRoot, mainClass)

		assertThat(secondRunner.launched).isEmpty()
		assertThat(summary.skipped).isEqualTo(3)
		assertThat(summary.completed).isEqualTo(0)
	}

	@Test
	@DisplayName("resumption is per run, not all-or-nothing")
	fun resumesPartially() {
		driverWith(RecordingRunner()).run(grid(repeat = 1), outputRoot, mainClass)

		val secondRunner = RecordingRunner()
		val summary = driverWith(secondRunner).run(grid(repeat = 3), outputRoot, mainClass)

		assertThat(summary.skipped).isEqualTo(1)
		assertThat(secondRunner.launched).hasSize(2)
	}

	@Test
	@DisplayName("a timed-out run is recorded as TIMEOUT_ABORT rather than left absent")
	fun timeoutIsRecorded() {
		// An absent failed run silently improves the arm's measured success rate — the one thing a
		// measurement task must never do.
		val runner =
			RecordingRunner(behaviour = { SweepProcessResult(exitCode = null, timedOut = true) })
		val summary = driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		assertThat(summary.aborted).isEqualTo(1)
		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written).hasSize(1)
		val snapshot = written.single()
		assertThat(snapshot.endCause).isEqualTo(RunEndCause.TIMEOUT_ABORT)
		assertThat(snapshot.completedNaturally).isEqualTo(false)
		assertBreakerAndLatencyNotRecorded(snapshot)
	}

	/**
	 * Issue #676 fix round 2: the completed runs of a dispatcher-free cell are recorded under
	 * [DispatcherArm.NO_DISPATCHER], so its aborted runs must be too. Under `RULE_BASED` they would
	 * add failing runs to that arm's gate counts -- 9 control runs + 1 aborted `multiTrainLoop` run
	 * would reach `MIN_RUN_COUNT`.
	 */
	@Test
	@DisplayName("an aborted run of a dispatcher-free cell is written under the NO_DISPATCHER arm")
	fun abortedDispatcherFreeRunKeepsItsArm() {
		val runner = RecordingRunner(behaviour = { SweepProcessResult(exitCode = null, timedOut = true) })

		driverWith(runner).run(grid(repeat = 1, examples = listOf(ExampleNames.MULTI_TRAIN_LOOP)), outputRoot, mainClass)

		val snapshot = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot).single()
		assertThat(snapshot.endCause).isEqualTo(RunEndCause.TIMEOUT_ABORT)
		assertThat(snapshot.arm).isEqualTo(DispatcherArm.NO_DISPATCHER)
		assertThat(outputRoot.resolve("no_dispatcher").toFile().isDirectory, "arm directory").isEqualTo(true)
		// Issue #1306: the per-network Performance table needs the network of an aborted run too.
		assertThat(snapshot.example, "example").isEqualTo(ExampleNames.MULTI_TRAIN_LOOP)
		// Issue #1306 fix round 1: a timed-out run keeps its whole-run wall, the run most over budget.
		assertThat(snapshot.processWallSeconds, "whole-run wall").isNotNull()
	}

	/**
	 * Issue #1306 fix round 1: the driver times every forked run and writes the whole-run wall (JVM
	 * start, network loading, run, persistence) into the JSON the child wrote. Presence only.
	 */
	@Test
	fun `a completed run carries the whole-run wall the driver measured`() {
		driverWith(RecordingRunner()).run(grid(repeat = 1), outputRoot, mainClass)

		val snapshot = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot).single()
		assertThat(snapshot.endCause).isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(snapshot.processWallSeconds, "whole-run wall").isNotNull()
	}

	@Test
	@DisplayName("a child that dies without recording anything is written as CRASH")
	fun crashIsRecorded() {
		val runner =
			RecordingRunner(
				// A JVM abort; exit 3 is the run watchdog's engine stall (Issue #1485), see below.
				behaviour = { SweepProcessResult(exitCode = JVM_ABORT_EXIT_CODE, timedOut = false) },
				writesSnapshot = false
			)
		val summary = driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		assertThat(summary.failed).isEqualTo(1)
		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		val snapshot = written.single()
		assertThat(snapshot.endCause).isEqualTo(RunEndCause.CRASH)
		assertBreakerAndLatencyNotRecorded(snapshot)
	}

	@Test
	@DisplayName("Issue #1485: a child that exits 3 without a run JSON is written as ENGINE_STALLED")
	fun engineStallWithoutJsonIsRecordedAsEngineStalled() {
		val runner =
			RecordingRunner(
				behaviour = { SweepProcessResult(exitCode = ENGINE_STALLED_EXIT_CODE, timedOut = false) },
				writesSnapshot = false
			)
		val summary = driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		assertThat(summary.failed).isEqualTo(1)
		val snapshot = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot).single()
		assertThat(snapshot.endCause).isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(snapshot.completedNaturally).isFalse()
	}

	@Test
	@DisplayName("Issue #1485: a child that exits 3 after writing its run JSON keeps its own ENGINE_STALLED record")
	fun engineStallWithJsonKeepsTheChildRecord() {
		driverWith(runnerWritingLogAndSnapshot("stalled\n", RunEndCause.ENGINE_STALLED, exitCode = ENGINE_STALLED_EXIT_CODE))
			.run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written).hasSize(1)
		assertThat(written.single().endCause).isEqualTo(RunEndCause.ENGINE_STALLED)
	}

	/**
	 * Issue #1104: a TIMEOUT_ABORT or CRASH child JVM ended before finishAndPersist could run, so
	 * its breaker state and tick latency are unknowable from outside. Both go through
	 * abortedSnapshot and must stay null -- "not recorded" -- rather than read as "the breaker never
	 * opened" or enter RunReportAggregator's latency medians as zeros (see DispatcherRunSnapshot's
	 * KDoc and GOAL_10_SP2C14_RELIABILITY_REPORT.md §3.4). The stale-origin refusal count (Issue
	 * #1365) and the skipped NEXT SECTION offer counts (Issue #1302) are unknowable the same way and
	 * must stay null too.
	 */
	private fun assertBreakerAndLatencyNotRecorded(snapshot: DispatcherRunSnapshot) {
		assertThat(snapshot.staleOriginRefusalsAfterSilentCycle).isNull()
		assertThat(snapshot.skippedNextSectionOffers).isNull()
		assertThat(snapshot.offeredNextSectionHops).isNull()
		assertThat(snapshot.skippedNextSectionOffersStandingAtSignal).isNull()
		assertThat(snapshot.longestSkippedOfferStreakCycles).isNull()
		assertThat(snapshot.longestSkippedOfferStreakSimSeconds).isNull()
		assertThat(snapshot.circuitBreakerState).isNull()
		assertThat(snapshot.circuitBreakerTotalSkips).isNull()
		assertThat(snapshot.circuitBreakerOpenCount).isNull()
		assertThat(snapshot.latencyP50Ms).isNull()
		assertThat(snapshot.latencyP95Ms).isNull()
		assertThat(snapshot.latencyMaxMs).isNull()
	}

	@Test
	@DisplayName("a clean exit that recorded nothing is a failure, not a success")
	fun silentNonRunIsAFailure() {
		// Exit 0 with no run JSON means the example ran without a dispatcher, or persistence
		// failed. Counting it as completed would pad the denominator with an empty measurement.
		val runner = RecordingRunner(writesSnapshot = false)
		val summary = driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		assertThat(summary.failed).isEqualTo(1)
		assertThat(summary.completed).isEqualTo(0)
	}

	@Test
	fun `a timed-out run is not retried on resume, but is not repeated either`() {
		val runner =
			RecordingRunner(behaviour = { SweepProcessResult(exitCode = null, timedOut = true) })
		driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		val secondRunner = RecordingRunner()
		val summary = driverWith(secondRunner).run(grid(repeat = 1), outputRoot, mainClass)

		assertThat(secondRunner.launched).isEmpty()
		assertThat(summary.skipped).isEqualTo(1)
	}

	@Test
	fun `each launch carries the cell parameters and its own deterministic run id`() {
		val runner = RecordingRunner()
		driverWith(runner).run(grid(repeat = 1, temperatures = listOf(0.28, 0.5)), outputRoot, mainClass)

		val temperatures =
			runner.launched.map { it.systemProperties.getValue("interlocksim.dispatcher.temperature") }
		assertThat(temperatures.toSet()).isEqualTo(setOf("0.28", "0.5"))

		val runIds = runner.launched.map { it.systemProperties.getValue("interlocksim.dispatcher.runId") }
		assertThat(runIds.toSet()).hasSize(2)
		assertThat(runner.launched.all { it.systemProperties["interlocksim.dispatcher.runsRoot"] == outputRoot.toString() })
			.isTrue()
	}

	/**
	 * Issue #893 iteration 2: `inferenceTimeoutSeconds` flows from the grid JSON through
	 * [SweepCell.systemProperties] into the child's `-D` flags exactly like `temperature` does above
	 * — this is the sweep-side half of making the LLM's per-cycle deadline grid-drivable.
	 */
	@Test
	@DisplayName("a grid-supplied inferenceTimeoutSeconds reaches the child as a -D property")
	fun inferenceTimeoutSecondsReachesTheChild() {
		val runner = RecordingRunner()
		val grid =
			SweepGrid(
				endTimeSeconds = 60,
				repeat = 1,
				perRunTimeoutSeconds = 30,
				axes = SweepAxes(inferenceTimeoutSeconds = listOf(90L))
			)
		driverWith(runner).run(grid, outputRoot, mainClass)

		val values =
			runner.launched.map { it.systemProperties.getValue("interlocksim.dispatcher.inferenceTimeoutSeconds") }
		assertThat(values).containsExactly("90")
	}

	/** The mirror case: an axis the grid never mentions must not appear in the child's -D flags at all. */
	@Test
	@DisplayName("an omitted inferenceTimeoutSeconds axis passes no -D property, so the child keeps its own default")
	fun omittedInferenceTimeoutSecondsReachesNoChildProperty() {
		val runner = RecordingRunner()
		driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		val hasProperty =
			runner.launched
				.single()
				.systemProperties
				.containsKey("interlocksim.dispatcher.inferenceTimeoutSeconds")
		assertThat(hasProperty).isFalse()
	}

	// ── FATAL-exception log scanning (measurement-integrity fix for #834's C2 condition) ──────

	/**
	 * A child that writes [logContent] to its log, persists its own run JSON ending in [endCause],
	 * and exits with [exitCode] — exit 1 with [RunEndCause.TERMINATED_EARLY] is the shape `Main`
	 * produces when the kDisco queue drains early (Issue #909).
	 */
	private companion object {
		/** The exit code of a JVM that aborted (134), a crash with no run JSON. */
		const val JVM_ABORT_EXIT_CODE = 134
	}

	private fun runnerWritingLogAndSnapshot(
		logContent: String,
		endCause: RunEndCause = RunEndCause.NATURAL_COMPLETION,
		exitCode: Int = 0,
		capturedFatalCount: Long? = null
	): SweepProcessRunner =
		SweepProcessRunner { request ->
			Files.writeString(request.logFile, logContent)
			val runId = request.systemProperties.getValue("interlocksim.dispatcher.runId")
			DefaultRunSnapshotStore(outputRoot).write(
				abortedSnapshot(
					runId,
					DispatcherArm.LLM_TOOL_CALLING,
					SweepAxes().cells().single().runParameters(),
					endCause
				).copy(
					completedNaturally = endCause == RunEndCause.NATURAL_COMPLETION,
					capturedFatalSimExceptionCount = capturedFatalCount
				)
			)
			SweepProcessResult(exitCode = exitCode, timedOut = false)
		}

	@Test
	@DisplayName(
		"a real PathSeparatorChangeException[FATAL] line in the child's log — not a hand-typed " +
			"literal — is patched into the persisted run JSON"
	)
	fun fatalExceptionInLogIsPatchedIntoTheRunJson() {
		// PathSeparatorChangeException, not SimulationException: this is exactly the reachable
		// switch-setup producer that a class-name-prefix-only scanner would have missed, so this
		// test exercises the real end-to-end shape, not an assumed literal.
		val realLine =
			PathSeparatorChangeException(
				"switch doesn't join this segments",
				mockk<PathSeparator>(relaxed = true)
			).toString()
		driverWith(runnerWritingLogAndSnapshot("$realLine\n")).run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written).hasSize(1)
		assertThat(written.single().loggedFatalSimExceptionCount).isEqualTo(1L)
		assertThat(written.single().loggedFatalSimExceptionFirstMessage).isEqualTo(realLine)
	}

	/**
	 * Issue #1306 fix round 1 and Issue #1296: an exit-1 run (Main's TERMINATED_EARLY, which wrote its
	 * own JSON) gets its whole-run wall, and the FATAL scan of its log is patched into that JSON.
	 */
	@Test
	@DisplayName("an exit-1 run that wrote its JSON gets its whole-run wall and its FATAL scan")
	fun terminatedEarlyRunGetsItsWholeRunWallAndFatalScan() {
		val realLine =
			PathSeparatorChangeException(
				"switch doesn't join this segments",
				mockk<PathSeparator>(relaxed = true)
			).toString()
		val runner =
			SweepProcessRunner { request ->
				Files.writeString(request.logFile, "$realLine\n")
				val runId = request.systemProperties.getValue("interlocksim.dispatcher.runId")
				DefaultRunSnapshotStore(outputRoot).write(
					abortedSnapshot(
						runId,
						DispatcherArm.LLM_TOOL_CALLING,
						SweepAxes().cells().single().runParameters(),
						RunEndCause.TERMINATED_EARLY
					)
				)
				SweepProcessResult(exitCode = 1, timedOut = false)
			}

		driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot).single()
		assertThat(written.endCause).isEqualTo(RunEndCause.TERMINATED_EARLY)
		assertThat(written.processWallSeconds, "whole-run wall").isNotNull()
		assertThat(written.loggedFatalSimExceptionCount, "FATAL count").isEqualTo(1L)
		assertThat(written.loggedFatalSimExceptionFirstMessage, "FATAL first message").isEqualTo(realLine)
	}

	@Test
	@DisplayName("a run whose log is clean reports loggedFatalSimExceptionCount = 0, not absent")
	fun cleanLogReportsZeroLoggedFatalSimExceptionsNotAbsent() {
		val runner = runnerWritingLogAndSnapshot("Simulation completed normally\n")
		driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written.single().loggedFatalSimExceptionCount).isEqualTo(0L)
		assertThat(written.single().loggedFatalSimExceptionFirstMessage).isNull()
	}

	@Test
	@DisplayName("a run whose log was never written keeps loggedFatalSimExceptionCount absent, not zero")
	fun missingLogKeepsLoggedFatalSimExceptionCountAbsent() {
		// The default RecordingRunner never touches request.logFile — the same shape as a real
		// ForkedJvmSweepProcessRunner that could not create the log file at all.
		driverWith(RecordingRunner()).run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written.single().loggedFatalSimExceptionCount).isNull()
	}

	@Test
	@DisplayName("a timed-out run still carries a logged FATAL finding (a real TrackOperationException line) from its log")
	fun timedOutRunStillCarriesALoggedFatalFindingFromItsLog() {
		val realLine =
			TrackOperationException("track operation failed", mockk<StaticTrack>(relaxed = true)).toString()
		val runner =
			SweepProcessRunner { request ->
				Files.writeString(request.logFile, "$realLine\n")
				SweepProcessResult(exitCode = null, timedOut = true)
			}
		driverWith(runner).run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written.single().endCause).isEqualTo(RunEndCause.TIMEOUT_ABORT)
		assertThat(written.single().loggedFatalSimExceptionCount).isEqualTo(1L)
	}

	/**
	 * Issue #1296: a child that exits 1 is `Main`'s TERMINATED_EARLY, and the run already persisted
	 * its own JSON before exiting. The #1276 sweep had six such runs, every one with a FATAL in its
	 * log, and the report showed `n/a` for all six because only exit-0 runs got the scan patched in.
	 */
	@Test
	@DisplayName("a run that exits 1 after writing its own JSON carries the FATAL found in its log")
	fun exitOneRunCarriesTheFatalFromItsLog() {
		val realLine =
			TrackOperationException("track operation failed", mockk<StaticTrack>(relaxed = true)).toString()
		driverWith(runnerWritingLogAndSnapshot("$realLine\n", RunEndCause.TERMINATED_EARLY, exitCode = 1))
			.run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written).hasSize(1)
		assertThat(written.single().endCause).isEqualTo(RunEndCause.TERMINATED_EARLY)
		assertThat(written.single().loggedFatalSimExceptionCount).isEqualTo(1L)
		assertThat(written.single().loggedFatalSimExceptionFirstMessage).isEqualTo(realLine)
	}

	@Test
	@DisplayName("a run that exits 1 with a clean log reports zero FATALs, not absent")
	fun exitOneRunWithACleanLogReportsZero() {
		driverWith(runnerWritingLogAndSnapshot("queue drained\n", RunEndCause.TERMINATED_EARLY, exitCode = 1))
			.run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(written).hasSize(1)
		assertThat(written.single().loggedFatalSimExceptionCount).isEqualTo(0L)
	}

	/**
	 * Issue #1625: the child counted its FATALs from inside the run; the driver keeps its log scan as a cross-check,
	 * and the sweep report names a run whose two counts differ (Logback renders a logged throwable without the marker,
	 * and an uncaught one bypasses Logback, so the two can differ).
	 */
	@Test
	@DisplayName("the sweep report names a run whose in-run FATAL count differs from its log scan")
	fun reportNamesARunWhoseInRunCountDiffersFromItsLogScan() {
		val realLine =
			TrackOperationException("track operation failed", mockk<StaticTrack>(relaxed = true)).toString()
		driverWith(runnerWritingLogAndSnapshot("$realLine\n", capturedFatalCount = 3L))
			.run(grid(repeat = 1), outputRoot, mainClass)

		val written = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot).single()
		assertThat(written.capturedFatalSimExceptionCount, "in-run count, kept").isEqualTo(3L)
		assertThat(written.loggedFatalSimExceptionCount, "log scan").isEqualTo(1L)
		val section =
			Files
				.readString(outputRoot.resolve("report.md"))
				.substringAfter("## FATAL Count Cross-Check")
				.substringBefore("## ")
		// Arm | RunId | In-run count | Log-scan count
		assertThat(section).contains("| ${DispatcherArm.LLM_TOOL_CALLING} | ${written.runId} | 3 | 1 |")
	}

	@Test
	@DisplayName("the sweep report names no run when the in-run FATAL count equals the log scan")
	fun reportNamesNoRunWhenTheCountsAgree() {
		driverWith(runnerWritingLogAndSnapshot("Simulation completed normally\n", capturedFatalCount = 0L))
			.run(grid(repeat = 1), outputRoot, mainClass)

		val section =
			Files
				.readString(outputRoot.resolve("report.md"))
				.substringAfter("## FATAL Count Cross-Check")
				.substringBefore("## ")
		assertThat(section).contains("No run's in-run FATAL count differs from its log scan.")
	}

	@Test
	@DisplayName("the report of a sweep counts the FATAL of a run that exited 1 under its arm")
	fun reportCountsTheFatalOfAnExitOneRun() {
		val realLine =
			TrackOperationException("track operation failed", mockk<StaticTrack>(relaxed = true)).toString()
		driverWith(runnerWritingLogAndSnapshot("$realLine\n", RunEndCause.TERMINATED_EARLY, exitCode = 1))
			.run(grid(repeat = 1), outputRoot, mainClass)

		val report = Files.readString(outputRoot.resolve("report.md"))
		val section =
			report.substringAfter("## Logged FATAL Simulation Exceptions").substringBefore("## Per-Run Detail")
		// Arm | Runs | Runs with FATAL | Runs scanned | Runs not scanned
		assertThat(section).contains("| ${DispatcherArm.LLM_TOOL_CALLING} | 1 | 1 | 1 | 0 |")
	}

	@Test
	fun `a completed sweep renders the report next to its own runs`() {
		driverWith(RecordingRunner()).run(grid(repeat = 2), outputRoot, mainClass)

		val report = outputRoot.resolve("report.md")
		assertThat(Files.exists(report)).isTrue()
		assertThat(Files.readString(report)).contains("## Parameter Sweep")
	}

	/**
	 * Issue #1333: a sweep over two examples with equal parameters renders a Parameter Sweep row per
	 * example, each with that example's own run count, while Arm Comparison pools both.
	 */
	@Test
	fun `a sweep over two examples renders one sweep row per example`() {
		val examples = listOf(ExampleNames.SHUNTING_LOOP_AI, ExampleNames.CERVENY_UJEZD_AI)
		driverWith(RecordingRunner()).run(grid(repeat = 2, examples = examples), outputRoot, mainClass)

		val report = Files.readString(outputRoot.resolve("report.md"))
		val hygieneRows =
			report
				.substringAfter("### Decision Hygiene")
				.substringBefore("### Railway Outcomes")
				.lines()
				.filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING} ") }
		assertThat(hygieneRows).hasSize(2)
		for (example in examples) {
			assertThat(hygieneRows.single { it.contains("| $example | ") }, example)
				.contains("| $example | ${ParameterSweepCellKey.UNRECORDED} | 2 | ")
		}
		assertThat(report).contains("| ${DispatcherArm.LLM_TOOL_CALLING} | 4 |")
	}

	@Test
	@DisplayName("an aborted run writes the command source of its arm and no counted automatics (Issue #1476)")
	fun abortedSnapshotCarriesTheCommandSource() {
		val params = SweepAxes().cells().single().runParameters()
		val snapshot = abortedSnapshot("aborted", DispatcherArm.LLM_TOOL_CALLING, params, RunEndCause.TIMEOUT_ABORT)

		assertThat(snapshot.commandSource).isEqualTo(CommandSource(CommandSourceKind.LLM, params.model))
		// Not measured: an absent counter is never clean.
		assertThat(snapshot.countedAutomatics).isNull()
		assertThat(CleanRunRule.isClean(snapshot)).isFalse()
	}
}
