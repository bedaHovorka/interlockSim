/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * Unit tests for [RunReportAggregator] and [ArmReport].
 *
 * All tests use synthetic [DispatcherRunSnapshot] fixtures — no live Ollama required.
 *
 * @since Issue #846 (SP2c.23 — cross-run aggregator + Markdown report + Gradle task)
 */
class RunReportAggregatorTest {
	private val store =
		mockk<RunSnapshotStore> {
			every { readAll(any<Path>()) } returns emptyList()
			every { write(any()) } throws UnsupportedOperationException("test-only store")
		}
	private val aggregator = RunReportAggregator(store)

	// ── Gate logic ────────────────────────────────────────────────────────────

	@Test
	fun `runPassed requires completedNaturally, no terminalFallback, and c7Clean`() {
		assertThat(aggregator.runPassed(runSnapshot(completedNaturally = true, fallback = false, c7Clean = true))).isTrue()
		assertThat(aggregator.runPassed(runSnapshot(completedNaturally = false, fallback = false, c7Clean = true))).isFalse()
		assertThat(aggregator.runPassed(runSnapshot(completedNaturally = true, fallback = true, c7Clean = true))).isFalse()
		assertThat(aggregator.runPassed(runSnapshot(completedNaturally = true, fallback = false, c7Clean = false))).isFalse()
	}

	/**
	 * Issue #930: a starved run is recorded as [RunEndCause.STARVED], which
	 * `DefaultDispatcherRunRecorder` turns into `completedNaturally = false`. Nothing in the gate
	 * predicate had to change for that to be rejected — this test pins that the composition works,
	 * so a later "simplification" of the recorder cannot silently let a dead railway pass again.
	 */
	@Test
	fun `runPassed rejects a STARVED run`() {
		val starved =
			runSnapshot(completedNaturally = false, fallback = false, c7Clean = true)
				.copy(
					endCause = RunEndCause.STARVED,
					railwayOutcome = RailwayOutcome(journeysCompleted = 0L, trainsExited = 0L)
				)

		assertThat(aggregator.runPassed(starved)).isFalse()
	}

	// ── Actionable-rate gate composition (Issue #927) ──────────────────────────

	@Test
	fun `runPassed fails below MIN_ACTIONABLE_RATE even when every other condition passes`() {
		val belowThreshold =
			runSnapshot(
				completedNaturally = true,
				fallback = false,
				c7Clean = true,
				arm = DispatcherArm.LLM_TOOL_CALLING,
				actionableTickRate = RunReportAggregator.MIN_ACTIONABLE_RATE - 0.01
			)
		assertThat(aggregator.runPassed(belowThreshold)).isFalse()
	}

	@Test
	fun `runPassed passes at or above MIN_ACTIONABLE_RATE when every other condition passes`() {
		val atThreshold =
			runSnapshot(
				completedNaturally = true,
				fallback = false,
				c7Clean = true,
				arm = DispatcherArm.LLM_TOOL_CALLING,
				actionableTickRate = RunReportAggregator.MIN_ACTIONABLE_RATE
			)
		assertThat(aggregator.runPassed(atThreshold)).isTrue()
	}

	/**
	 * Proves the "AND" composition (Issue #927): a run with a clean railway outcome (good
	 * completedNaturally/fallback/c7Clean) but a low actionable rate must still fail, and a run
	 * with a high actionable rate but a dirty railway outcome must also still fail — neither
	 * factor alone can carry the gate.
	 */
	@Test
	fun `runPassed requires both a passing railway outcome AND an adequate actionable rate`() {
		val llm = DispatcherArm.LLM_TOOL_CALLING
		val goodRailwayLowRate =
			runSnapshot(arm = llm, completedNaturally = true, fallback = false, c7Clean = true, actionableTickRate = 0.1)
		val badRailwayHighRate =
			runSnapshot(arm = llm, completedNaturally = false, fallback = false, c7Clean = true, actionableTickRate = 1.0)
		val bothGood =
			runSnapshot(arm = llm, completedNaturally = true, fallback = false, c7Clean = true, actionableTickRate = 1.0)

		assertThat(aggregator.runPassed(goodRailwayLowRate)).isFalse()
		assertThat(aggregator.runPassed(badRailwayHighRate)).isFalse()
		assertThat(aggregator.runPassed(bothGood)).isTrue()
	}

	/**
	 * The measured #895 defect. A [DispatcherArm.RULE_BASED] run never consults an LLM, so it
	 * records `totalTicks = 0` and therefore `actionableTickRate = 0.0`. Applying the #927
	 * actionable-rate clause to it failed a control arm that had just delivered eleven train
	 * exits on every one of its ten runs.
	 *
	 * The #895 campaign printed exactly that: `| RULE_BASED | 10 | 0 | FAIL | ... 0.000 ... |`,
	 * where #847 and #834 had both published the same control arm as 10/10 PASS. The clause is a
	 * statement about LLM decision quality and has no meaning for an arm that makes no LLM
	 * decisions.
	 */
	@Test
	fun `runPassed does not apply the actionable-rate clause to the rule-based arm`() {
		val control =
			runSnapshot(
				arm = DispatcherArm.RULE_BASED,
				completedNaturally = true,
				fallback = false,
				c7Clean = true,
				llmSuccessRate = 0.0,
				actionableTickRate = 0.0,
				railwayOutcome = RailwayOutcome(journeysCompleted = 11L, trainsEntered = 15L, trainsExited = 11L)
			)

		assertThat(aggregator.runPassed(control)).isTrue()
	}

	/**
	 * The same zero rate on an LLM arm is a real failure, not an exemption — the guard is scoped
	 * to the arm that cannot produce the measurement, not to the value zero.
	 */
	@Test
	fun `runPassed still applies the actionable-rate clause to an LLM arm`() {
		val llm =
			runSnapshot(
				arm = DispatcherArm.LLM_TOOL_CALLING,
				completedNaturally = true,
				fallback = false,
				c7Clean = true,
				actionableTickRate = 0.0
			)

		assertThat(aggregator.runPassed(llm)).isFalse()
	}

	/**
	 * The outcome term (#895). A run that completes naturally with a clean decision record can
	 * still have moved almost nothing, and nothing in the pre-#895 predicate noticed.
	 * [RunReportAggregator.MIN_TRAINS_EXITED] is derived from the deterministic control arm, not
	 * from the LLM arm it judges.
	 */
	@Test
	fun `runPassed fails a naturally completed run that moved too few trains`() {
		val weak =
			runSnapshot(
				arm = DispatcherArm.LLM_TOOL_CALLING,
				completedNaturally = true,
				fallback = false,
				c7Clean = true,
				actionableTickRate = 1.0,
				railwayOutcome =
					RailwayOutcome(
						journeysCompleted = 3L,
						trainsEntered = 15L,
						trainsExited = RunReportAggregator.MIN_TRAINS_EXITED - 1
					)
			)
		val adequate =
			runSnapshot(
				arm = DispatcherArm.LLM_TOOL_CALLING,
				completedNaturally = true,
				fallback = false,
				c7Clean = true,
				actionableTickRate = 1.0,
				railwayOutcome =
					RailwayOutcome(
						journeysCompleted = 6L,
						trainsEntered = 15L,
						trainsExited = RunReportAggregator.MIN_TRAINS_EXITED
					)
			)

		assertThat(aggregator.runPassed(weak)).isFalse()
		assertThat(aggregator.runPassed(adequate)).isTrue()
	}

	/**
	 * An absent exit count is "not measured", never "zero" — the same rule [RailwayOutcome] and
	 * [RailwayProgress] already follow. A run nobody measured must not be failed by a term that
	 * had nothing to read.
	 */
	@Test
	fun `runPassed ignores the outcome term when the exit count was not measured`() {
		val unmeasured =
			runSnapshot(
				arm = DispatcherArm.LLM_TOOL_CALLING,
				completedNaturally = true,
				fallback = false,
				c7Clean = true,
				actionableTickRate = 1.0,
				railwayOutcome = RailwayOutcome.UNMEASURED
			)

		assertThat(aggregator.runPassed(unmeasured)).isTrue()
	}

	@Test
	fun `aggregate computes median actionableTickRate correctly`() {
		val snapshots =
			listOf(
				runSnapshot(runId = "a1", actionableTickRate = 0.4),
				runSnapshot(runId = "a2", actionableTickRate = 0.7),
				runSnapshot(runId = "a3", actionableTickRate = 0.9)
			)
		val report = aggregator.aggregate(snapshots)
		// Sorted: [0.4, 0.7, 0.9] -> median is 0.7
		assertThat(report.medianActionableTickRate).isEqualTo(0.7)
	}

	@Test
	fun `gatePassed requires runCount ge 10 and passingRuns ge 8 and all c7Clean`() {
		// 10 passing runs, all c7Clean → gate passes
		val tenPassing = (1..10).map { i -> runSnapshot(runId = "r$i", c7Clean = true) }
		val report = aggregator.aggregate(tenPassing)
		assertThat(report.gatePassed).isTrue()
		assertThat(report.passingRuns).isEqualTo(10)
	}

	@Test
	fun `gatePassed fails when fewer than 10 runs even if all pass`() {
		val nineRuns = (1..9).map { i -> runSnapshot(runId = "r$i", c7Clean = true) }
		val report = aggregator.aggregate(nineRuns)
		assertThat(report.gatePassed).isFalse()
	}

	@Test
	fun `gatePassed fails when fewer than 8 passing runs even at runCount 10`() {
		// 7 passing + 3 failing (completedNaturally = false) → 7 < 8
		val snapshots =
			(1..7).map { i -> runSnapshot(runId = "p$i", c7Clean = true) } +
				(1..3).map { i -> runSnapshot(runId = "f$i", completedNaturally = false, c7Clean = true) }
		val report = aggregator.aggregate(snapshots)
		assertThat(report.gatePassed).isFalse()
		assertThat(report.passingRuns).isEqualTo(7)
	}

	@Test
	fun `single non-c7Clean run fails entire arm even at 10 of 10 completions`() {
		// 9 clean passing + 1 non-c7Clean (but completedNaturally) → gate must fail
		val snapshots =
			(1..9).map { i -> runSnapshot(runId = "c$i", c7Clean = true) } +
				listOf(runSnapshot(runId = "dirty", c7Clean = false))
		val report = aggregator.aggregate(snapshots)

		assertThat(report.runCount).isEqualTo(10)
		// passingRuns counts only runs where c7Clean=true as well
		assertThat(report.passingRuns).isEqualTo(9)
		// allC7Clean is false → gate must fail regardless of counts
		assertThat(report.allC7Clean).isFalse()
		assertThat(report.gatePassed).isFalse()
	}

	@Test
	fun `allC7Clean is false when any snapshot has c7Clean false`() {
		val snapshots =
			listOf(
				runSnapshot(runId = "a", c7Clean = true),
				runSnapshot(runId = "b", c7Clean = false)
			)
		val report = aggregator.aggregate(snapshots)
		assertThat(report.allC7Clean).isFalse()
	}

	// ── Aggregation ───────────────────────────────────────────────────────────

	@Test
	fun `aggregate on empty list produces zero-count report with gatePassed false`() {
		val report = aggregator.aggregate(emptyList())
		assertThat(report.runCount).isEqualTo(0)
		assertThat(report.gatePassed).isFalse()
	}

	@Test
	fun `aggregate computes median llmSuccessRate correctly`() {
		val snapshots =
			listOf(
				runSnapshot(runId = "r1", llmSuccessRate = 0.6),
				runSnapshot(runId = "r2", llmSuccessRate = 0.8),
				runSnapshot(runId = "r3", llmSuccessRate = 1.0)
			)
		val report = aggregator.aggregate(snapshots)
		// Sorted: [0.6, 0.8, 1.0] → median is 0.8
		assertThat(report.medianLlmSuccessRate).isEqualTo(0.8)
	}

	@Test
	fun `aggregate sums rejection counts across all runs`() {
		val snap1 = runSnapshot(runId = "s1", rejections = mapOf(RejectionCode.UNKNOWN_TRAIN to 3L))
		val snap2 = runSnapshot(runId = "s2", rejections = mapOf(RejectionCode.UNKNOWN_TRAIN to 2L))
		val report = aggregator.aggregate(listOf(snap1, snap2))
		assertThat(report.rejectionCounts[RejectionCode.UNKNOWN_TRAIN.denialCode]).isEqualTo(5L)
	}

	@Test
	fun `aggregate sums apply-failure counts across all runs`() {
		val snap1 = runSnapshot(runId = "af1", applyFailures = mapOf(ApplyFailureCode.ALL_PATHS_BLOCKED to 4L))
		val snap2 = runSnapshot(runId = "af2", applyFailures = mapOf(ApplyFailureCode.ALL_PATHS_BLOCKED to 1L))
		val report = aggregator.aggregate(listOf(snap1, snap2))
		assertThat(report.applyFailureCounts[ApplyFailureCode.ALL_PATHS_BLOCKED.denialCode]).isEqualTo(5L)
	}

	@Test
	fun `aggregate sums author counts across all runs`() {
		val snap1 = runSnapshot(runId = "au1", authorCounts = mapOf(ActionAuthor.LLM to 10L))
		val snap2 = runSnapshot(runId = "au2", authorCounts = mapOf(ActionAuthor.LLM to 5L))
		val report = aggregator.aggregate(listOf(snap1, snap2))
		assertThat(report.authorCounts[ActionAuthor.LLM]).isEqualTo(15L)
	}

	// ── Markdown rendering ────────────────────────────────────────────────────

	@Test
	fun `renderMarkdown produces non-empty string`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "md1")))
		val md = aggregator.renderMarkdown(listOf(report))
		assertThat(md).isNotEmpty()
	}

	@Test
	fun `renderMarkdown contains all table headings`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "tables")))
		val md = aggregator.renderMarkdown(listOf(report))

		assertThat(md).transform("contains Arm Comparison") { md.contains("## Arm Comparison") }.isTrue()
		assertThat(md).transform("contains Per-Run Detail") { md.contains("## Per-Run Detail") }.isTrue()
		assertThat(md).transform("contains Failure Modes") { md.contains("## Failure Modes") }.isTrue()
		assertThat(md).transform("contains Apply Failures") { md.contains("## Apply Failures") }.isTrue()
		assertThat(md).transform("contains Author Attribution") { md.contains("## Author Attribution") }.isTrue()
		assertThat(md).transform("contains Latency") { md.contains("## Latency") }.isTrue()
		assertThat(md).transform("contains Parameter Sweep") { md.contains("## Parameter Sweep") }.isTrue()
	}

	@Test
	fun `renderMarkdown per-run detail table has an LLM_SILENT_ALL_MOVING column`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "allmoving")))
		val md = aggregator.renderMarkdown(listOf(report))

		val hasColumn = md.contains("| LLM_SILENT_ALL_MOVING |")
		assertThat(hasColumn).isTrue()
	}

	@Test
	fun `renderMarkdown output is English only — no Czech strings`() {
		val snapshots = (1..10).map { i -> runSnapshot(runId = "en$i") }
		val report = aggregator.aggregate(snapshots)
		val md = aggregator.renderMarkdown(listOf(report))

		// Check that common Czech words do not appear in the output
		val czechPatterns =
			listOf(
				"Jízdní",
				"jízdní",
				"cesty",
				"cesta",
				"volnost",
				"závěr",
				"postaveno",
				"nástupník",
				"vlak",
				"stanice"
			)
		for (pattern in czechPatterns) {
			assertThat(md).doesNotContain(pattern)
		}
	}

	@Test
	fun `renderMarkdown shows PASS for arm with 10 passing runs`() {
		val snapshots = (1..10).map { i -> runSnapshot(runId = "pass$i") }
		val report = aggregator.aggregate(snapshots)
		val md = aggregator.renderMarkdown(listOf(report))
		assertThat(md).transform("contains PASS") { md.contains("PASS") }.isTrue()
	}

	@Test
	fun `renderMarkdown shows FAIL for arm with fewer than 10 runs`() {
		val snapshots = (1..5).map { i -> runSnapshot(runId = "fail$i") }
		val report = aggregator.aggregate(snapshots)
		val md = aggregator.renderMarkdown(listOf(report))
		assertThat(md).transform("contains FAIL") { md.contains("FAIL") }.isTrue()
	}

	// ── Seed, failed term and the 1-run gate (Issue #1726) ────────────────────

	@Test
	fun `a cell of one run shows n slash a for its gate, never PASS or FAIL`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "solo", arm = DispatcherArm.LLM_TOOL_CALLING)))

		val md = aggregator.renderMarkdown(listOf(report))

		val armRow = md.lines().first { it.startsWith("| LLM_TOOL_CALLING") }
		assertThat(armRow).contains(RunReportAggregator.GATE_SINGLE_RUN)
		assertThat(armRow).doesNotContain("FAIL")
		assertThat(armRow).doesNotContain("PASS")
	}

	@Test
	fun `a cell of two runs still shows the gate verdict`() {
		val snapshots = (1..2).map { runSnapshot(runId = "pair$it", arm = DispatcherArm.LLM_TOOL_CALLING) }

		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(snapshots)))

		assertThat(md.lines().first { it.startsWith("| LLM_TOOL_CALLING") }).contains("❌ FAIL")
	}

	@Test
	fun `Per-Run Detail names the traffic seed of every run and n slash a when it is unknown`() {
		val snapshots =
			listOf(
				runSnapshot(runId = "seeded").copy(trafficSeed = 41L),
				runSnapshot(runId = "unseeded").copy(trafficSeed = null)
			)

		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(snapshots)))

		assertThat(seedOf(md, "seeded")).isEqualTo("41")
		assertThat(seedOf(md, "unseeded")).isEqualTo("n/a")
	}

	@Test
	fun `Per-Run Detail names the seed of a pre-schema-37 dispatcher run from its replay header`() {
		// A LLM run JSON of schema 22-36 has no top-level trafficSeed key but its replay header names the seed
		// (seed 0 is a real seed, never unset); a rule-based arm records neither and stays n slash a.
		val dispatcherRun = runSnapshot(runId = "pre37").copy(trafficSeed = null, commandStream = streamWithSeed(0L))
		val ruleRun = runSnapshot(runId = "pre37rb").copy(trafficSeed = null)

		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(dispatcherRun, ruleRun))))

		assertThat(seedOf(md, "pre37")).isEqualTo("0")
		assertThat(seedOf(md, "pre37rb")).isEqualTo("n/a")
	}

	private fun seedOf(
		md: String,
		runId: String
	): String {
		val headerCells = rowCells(md.lines().first { it.startsWith("| Arm | RunId | Traffic seed |") })
		val seedColumn = headerCells.indexOf("Traffic seed")
		val rows = md.lines().filter { it.startsWith("| RULE_BASED | ") && rowCells(it).size == headerCells.size }
		return rowCells(rows.first { it.contains("| $runId |") })[seedColumn]
	}

	@Test
	fun `a run that fails one term names exactly that term and a passing run names none`() {
		val failing = runSnapshot(runId = "failing", fallback = true)
		val passing = runSnapshot(runId = "passing")

		// The literal wording is pinned once: a reader greps the report for these terms.
		assertThat(RunPassTerms.TERM_TERMINAL_FALLBACK).isEqualTo("terminalFallbackEngaged")
		assertThat(aggregator.failedRunTerms(failing)).isEqualTo(listOf(RunPassTerms.TERM_TERMINAL_FALLBACK))
		assertThat(aggregator.failedRunTerms(passing)).isEqualTo(emptyList())
		assertThat(aggregator.runPassed(failing)).isFalse()
		assertThat(aggregator.runPassed(passing)).isTrue()
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(failing, passing))))
		val failingRow = md.lines().first { it.startsWith("| RULE_BASED | failing |") }
		val passingRow = md.lines().first { it.startsWith("| RULE_BASED | passing |") }
		val termColumn = rowCells(md.lines().first { it.startsWith("| Arm | RunId |") }).indexOf("Failed run terms")
		assertThat(rowCells(failingRow)[termColumn]).isEqualTo(RunPassTerms.TERM_TERMINAL_FALLBACK)
		assertThat(rowCells(passingRow)[termColumn]).isEqualTo("-")
	}

	@Test
	fun `a run failing several terms lists each of them in the predicate order`() {
		val failing = runSnapshot(runId = "many", completedNaturally = false, fallback = true, c7Clean = false)

		assertThat(aggregator.failedRunTerms(failing))
			.isEqualTo(
				listOf(
					RunPassTerms.TERM_COMPLETED_NATURALLY,
					RunPassTerms.TERM_TERMINAL_FALLBACK,
					RunPassTerms.TERM_CLEAN
				)
			)
	}

	@Test
	fun `a dispatcher run failing the actionable-rate and the exit terms names both`() {
		val failing =
			runSnapshot(
				runId = "slow",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				actionableTickRate = RunReportAggregator.MIN_ACTIONABLE_RATE - 0.01,
				example = ExampleNames.SHUNTING_LOOP
			).copy(railwayOutcome = RailwayOutcome(journeysCompleted = 0L, trainsExited = 0L))

		assertThat(aggregator.failedRunTerms(failing))
			.isEqualTo(listOf(RunPassTerms.TERM_ACTIONABLE_RATE, RunPassTerms.TERM_EXIT))
	}

	@Test
	fun `renderMarkdown handles multiple arms without mixing rows`() {
		val ruleReport = aggregator.aggregate(listOf(runSnapshot(runId = "rb1", arm = DispatcherArm.RULE_BASED)))
		val llmReport = aggregator.aggregate(listOf(runSnapshot(runId = "llm1", arm = DispatcherArm.LLM_TOOL_CALLING)))
		val md = aggregator.renderMarkdown(listOf(ruleReport, llmReport))

		assertThat(md).transform("contains RULE_BASED") { md.contains("RULE_BASED") }.isTrue()
		assertThat(md).transform("contains LLM_TOOL_CALLING") { md.contains("LLM_TOOL_CALLING") }.isTrue()
	}

	@Test
	fun `p95LatencyMs reflects 95th percentile of per-run latencyP95Ms`() {
		val snapshots =
			(1..10).map { i ->
				runSnapshot(runId = "lat$i", latencyP95Ms = (i * 100L))
			}
		val report = aggregator.aggregate(snapshots)
		// Sorted latencies: 100..1000; p95 index = (10-1)*95/100 = 8 → value at index 8 = 900
		assertThat(report.p95LatencyMs).isEqualTo(900L)
	}

	@Test
	fun `p95LatencyMs is null when every run has null latency, and skips null runs when some are present`() {
		// Review finding #3 (Issue #834): an unmeasured run has null latencyP95Ms (absent, not
		// zero). The cross-run p95 must skip nulls rather than count them as 0, and be null only
		// when *every* run is unmeasured — never a bare 0 that would misread as "answered in 0 ms".
		val allNull =
			(1..10).map { i ->
				runSnapshot(runId = "rule$i", latencyP50Ms = null, latencyP95Ms = null, latencyMaxMs = null)
			}
		assertThat(aggregator.aggregate(allNull).p95LatencyMs).isNull()

		// 8 measured runs (100..800) + 2 unmeasured (null, skipped) -> p95 over the 8:
		// idx = (8-1)*95/100 = 6 -> sorted[6] = 700 (the cross-run linear-index percentile95).
		val mixed =
			(1..8).map { i -> runSnapshot(runId = "lat$i", latencyP95Ms = (i * 100L)) } +
				listOf(
					runSnapshot(runId = "rule1", latencyP95Ms = null),
					runSnapshot(runId = "rule2", latencyP95Ms = null)
				)
		assertThat(aggregator.aggregate(mixed).p95LatencyMs).isEqualTo(700L)
	}

	@Test
	fun `aggregate computes medianCorrectAt1 only from snapshots with oracle data`() {
		val snapshots =
			listOf(
				runSnapshot(runId = "o1", correctAt1 = 0.5),
				runSnapshot(runId = "o2", correctAt1 = 0.9)
			)
		val report = aggregator.aggregate(snapshots)
		assertThat(report.medianCorrectAt1).isEqualTo(0.7)
	}

	@Test
	fun `renderMarkdown shows correctAt1 value in Arm Comparison and Parameter Sweep when oracle data present`() {
		// Task 5 (#834) legitimately introduced "n/a" elsewhere in the report (invalid-action rate
		// and railway-outcome columns, for figures nothing measured), so this can no longer assert
		// a blanket absence of "n/a" — it must check the correctAt1 column specifically.
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "oracle1", correctAt1 = 0.75)))
		val md = aggregator.renderMarkdown(listOf(report))

		assertThat(md).transform("Arm Comparison shows correctAt1") { md.contains("| 0.750 |") }.isTrue()
		val hygieneCells = tableRowCells(hygieneSection(md), DispatcherArm.RULE_BASED.name)
		assertThat(hygieneCells[21]).isEqualTo("0.750")
	}

	@Test
	fun `renderMarkdown shows non-zero rejection, apply-failure, and author counts and a dirty C7 arm`() {
		val dirtySnapshot =
			runSnapshot(
				runId = "dirty1",
				c7Clean = false,
				rejections = mapOf(RejectionCode.UNKNOWN_TRAIN to 2L),
				applyFailures = mapOf(ApplyFailureCode.ALL_PATHS_BLOCKED to 3L),
				authorCounts = mapOf(ActionAuthor.LLM to 4L)
			)
		val report = aggregator.aggregate(listOf(dirtySnapshot))
		val md = aggregator.renderMarkdown(listOf(report))

		assertThat(md)
			.transform("shows rejection count") { md.contains("| ${RejectionCode.UNKNOWN_TRAIN} | 2 |") }
			.isTrue()
		assertThat(md)
			.transform("shows apply-failure count") { md.contains("| ${ApplyFailureCode.ALL_PATHS_BLOCKED} | 3 |") }
			.isTrue()
		assertThat(md).transform("shows author count") { md.contains("| ${ActionAuthor.LLM} | 4 |") }.isTrue()
		assertThat(md).transform("shows C7-not-clean as no") { md.contains("| no |") }.isTrue()
	}

	@Test
	fun `renderMarkdown falls back to placeholders for an arm report with no snapshots`() {
		// aggregate(emptyList()) is what DispatcherReliabilityReportKt.main() feeds in for an arm
		// with zero runs recorded yet — Latency and Parameter Sweep must render defaults, not throw.
		val emptyArmReport = aggregator.aggregate(emptyList())
		val md = aggregator.renderMarkdown(listOf(emptyArmReport))

		assertThat(md).transform("Parameter Sweep falls back to rule-based") { md.contains("rule-based") }.isTrue()
		assertThat(md).transform("Parameter Sweep falls back to unset seed") { md.contains("unset") }.isTrue()
	}

	@Test
	fun `renderMarkdown shows configured model and seed in Parameter Sweep`() {
		val report =
			aggregator.aggregate(
				listOf(runSnapshot(runId = "params1", model = "qwen2.5:7b-instruct", seed = 42L))
			)
		val md = aggregator.renderMarkdown(listOf(report))

		assertThat(md).transform("shows model") { md.contains("qwen2.5:7b-instruct") }.isTrue()
		assertThat(md).transform("shows seed") { md.contains("| 42 |") }.isTrue()
	}

	@Test
	fun `Parameter Sweep renders one row per parameter cell, not one per arm`() {
		// Issue #847 (SP2c.24): a sweep over two temperatures used to collapse into a single
		// LLM_TOOL_CALLING row labelled with whichever cell was read first — a "Parameter Sweep"
		// section that could not show two parameter values.
		val cold =
			listOf(
				runSnapshot(runId = "cold1", arm = DispatcherArm.LLM_TOOL_CALLING, temperature = 0.28),
				runSnapshot(runId = "cold2", arm = DispatcherArm.LLM_TOOL_CALLING, temperature = 0.28)
			)
		val hot =
			listOf(runSnapshot(runId = "hot1", arm = DispatcherArm.LLM_TOOL_CALLING, temperature = 0.5))
		val report = aggregator.aggregate(cold + hot)
		val md = aggregator.renderMarkdown(listOf(report))

		// Task 5 (#834): the Parameter Sweep section is now two tables (Decision Hygiene, Railway
		// Outcomes) sharing the same parameter-identity columns; check each table independently so
		// this assertion still means "one row per cell" rather than "one row per cell per table".
		val hygiene = hygieneSection(md)
		assertThat(hygiene).transform("shows the 0.28 cell") { it.contains("| 0.28 |") }.isTrue()
		assertThat(hygiene).transform("shows the 0.5 cell") { it.contains("| 0.5 |") }.isTrue()
		assertThat(hygiene)
			.transform("counts runs per cell, not per arm") {
				val dataRows = it.lines().filter { line -> line.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }
				dataRows.size == 2
			}.isTrue()

		val outcomes = outcomesSection(md)
		assertThat(outcomes)
			.transform("Railway Outcomes also has one row per cell") {
				val dataRows = it.lines().filter { line -> line.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }
				dataRows.size == 2
			}.isTrue()
	}

	@Test
	fun `Parameter Sweep row reports that cell's own run count`() {
		val report =
			aggregator.aggregate(
				listOf(
					runSnapshot(runId = "a1", arm = DispatcherArm.LLM_TOOL_CALLING, temperature = 0.28),
					runSnapshot(runId = "a2", arm = DispatcherArm.LLM_TOOL_CALLING, temperature = 0.28),
					runSnapshot(runId = "b1", arm = DispatcherArm.LLM_TOOL_CALLING, temperature = 0.9)
				)
			)
		val md = aggregator.renderMarkdown(listOf(report))
		val hygiene = hygieneSection(md)
		val rows =
			hygiene
				.lines()
				.filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }

		// Pooling the three runs into one row would report "3" against a single configuration.
		assertThat(rows.first { it.contains("| 0.28 |") })
			.transform("0.28 cell has 2 runs") { it.contains("| 2 | 2 |") }
			.isTrue()
		assertThat(rows.first { it.contains("| 0.9 |") })
			.transform("0.9 cell has 1 run") { it.contains("| 1 | 1 |") }
			.isTrue()
	}

	// ── Task 5 (#834): AC-required per-cell columns ─────────────────────────────

	@Test
	fun `Parameter Sweep reports every AC-required metric from known snapshot values`() {
		val snap =
			runSnapshot(
				runId = "ac1",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				llmSuccessRate = 0.75,
				noOpRate = 0.2,
				repairSuccessRate = 0.1,
				latencyP50Ms = 150L,
				latencyP95Ms = 250L,
				c7Clean = true,
				emittedByActionType = mapOf("MOVE_TRAIN" to 10L),
				rejections = mapOf(RejectionCode.UNKNOWN_TRAIN to 3L),
				ruleFallbackTicks = 2L,
				inferenceTimeoutSeconds = 90L,
				promptVariant = "v2",
				circuitBreakerFailureThreshold = 5,
				circuitBreakerCooldownSeconds = 45.0,
				railwayOutcome =
					RailwayOutcome(
						journeysCompleted = 5L,
						trainsEntered = 6L,
						trainsExited = 4L,
						maxConcurrentTrains = 3L,
						blockTransitions = 20L,
						conflicts = 1L,
						failedReservations = 2L,
						unresolvedAtRunEnd = 3L
					)
			)
		val report = aggregator.aggregate(listOf(snap))
		val md = aggregator.renderMarkdown(listOf(report))

		val hygieneCells = tableRowCells(hygieneSection(md), DispatcherArm.LLM_TOOL_CALLING.name)
		assertThat(hygieneCells[7]).isEqualTo("90")
		assertThat(hygieneCells[8]).isEqualTo("v2")
		assertThat(hygieneCells[9]).isEqualTo("5")
		assertThat(hygieneCells[10]).isEqualTo("45.0")
		assertThat(hygieneCells[16]).isEqualTo("0.750")
		// Invalid-action rate = 3 rejected / 10 emitted actions = 0.300 (action-scoped, not tick-scoped).
		assertThat(hygieneCells[17]).isEqualTo("0.300")
		assertThat(hygieneCells[18]).isEqualTo("0.200")
		assertThat(hygieneCells[19]).isEqualTo("0.100")
		assertThat(hygieneCells[22]).isEqualTo("150")
		assertThat(hygieneCells[23]).isEqualTo("250")
		assertThat(hygieneCells[24]).isEqualTo("yes")
		assertThat(hygieneCells[25]).isEqualTo("2")

		val outcomeCells = tableRowCells(outcomesSection(md), DispatcherArm.LLM_TOOL_CALLING.name)
		assertThat(outcomeCells[14]).isEqualTo("5")
		assertThat(outcomeCells[15]).isEqualTo("6")
		assertThat(outcomeCells[16]).isEqualTo("4")
		assertThat(outcomeCells[17]).isEqualTo("3")
		assertThat(outcomeCells[18]).isEqualTo("20")
		assertThat(outcomeCells[19]).isEqualTo("1")
		assertThat(outcomeCells[20]).isEqualTo("2")
		// Issue #1280: the run-end contentions are appended as the last column, so no existing column moves.
		assertThat(outcomeCells[21]).isEqualTo("3")
	}

	@Test
	fun `invalid-action rate is computed from emitted and rejected actions, not from ticks`() {
		// invalidOutputRate (tick-scoped) stays at its default 0.0 here; emitted=20 actions with 5
		// rejected gives an action-scoped rate of 0.25 — a value invalidOutputRate could never
		// produce from this fixture, so this pins that the two are not silently interchangeable.
		val snap =
			runSnapshot(
				runId = "action-rate",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				invalidOutputRate = 0.0,
				emittedByActionType = mapOf("MOVE_TRAIN" to 15L, "SET_SIGNAL" to 5L),
				rejections = mapOf(RejectionCode.UNKNOWN_TRAIN to 5L)
			)
		val report = aggregator.aggregate(listOf(snap))
		val md = aggregator.renderMarkdown(listOf(report))

		val cells = tableRowCells(hygieneSection(md), DispatcherArm.LLM_TOOL_CALLING.name)
		assertThat(cells[17]).isEqualTo("0.250")
	}

	@Test
	fun `invalid-action rate is n slash a, not zero, when no run in the cell emitted any action`() {
		val snap = runSnapshot(runId = "no-actions", arm = DispatcherArm.LLM_TOOL_CALLING)
		val report = aggregator.aggregate(listOf(snap))
		val md = aggregator.renderMarkdown(listOf(report))

		val cells = tableRowCells(hygieneSection(md), DispatcherArm.LLM_TOOL_CALLING.name)
		assertThat(cells[17]).isEqualTo("n/a")
	}

	@Test
	fun `cells differing only in inferenceTimeoutSeconds render as separate rows`() {
		val short = runSnapshot(runId = "short", arm = DispatcherArm.LLM_TOOL_CALLING, inferenceTimeoutSeconds = 30L)
		val long = runSnapshot(runId = "long", arm = DispatcherArm.LLM_TOOL_CALLING, inferenceTimeoutSeconds = 90L)
		val report = aggregator.aggregate(listOf(short, long))
		val md = aggregator.renderMarkdown(listOf(report))

		val rows = hygieneSection(md).lines().filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }
		assertThat(rows.size).isEqualTo(2)
		assertThat(rows.any { it.contains("| 30 |") }).isTrue()
		assertThat(rows.any { it.contains("| 90 |") }).isTrue()
	}

	@Test
	fun `cells differing only in promptVariant render as separate rows`() {
		val v1 = runSnapshot(runId = "pv1", arm = DispatcherArm.LLM_TOOL_CALLING, promptVariant = "prompt-v1")
		val v2 = runSnapshot(runId = "pv2", arm = DispatcherArm.LLM_TOOL_CALLING, promptVariant = "prompt-v2")
		val report = aggregator.aggregate(listOf(v1, v2))
		val md = aggregator.renderMarkdown(listOf(report))

		val rows = hygieneSection(md).lines().filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }
		assertThat(rows.size).isEqualTo(2)
		assertThat(rows.any { it.contains("| prompt-v1 |") }).isTrue()
		assertThat(rows.any { it.contains("| prompt-v2 |") }).isTrue()
	}

	@Test
	fun `cells differing only in circuitBreakerFailureThreshold render as separate rows`() {
		val low =
			runSnapshot(runId = "low", arm = DispatcherArm.LLM_TOOL_CALLING, circuitBreakerFailureThreshold = 2)
		val high =
			runSnapshot(runId = "high", arm = DispatcherArm.LLM_TOOL_CALLING, circuitBreakerFailureThreshold = 8)
		val report = aggregator.aggregate(listOf(low, high))
		val md = aggregator.renderMarkdown(listOf(report))

		val rows = hygieneSection(md).lines().filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }
		assertThat(rows.size).isEqualTo(2)
		assertThat(rows.any { it.contains("| 2 |") }).isTrue()
		assertThat(rows.any { it.contains("| 8 |") }).isTrue()
	}

	@Test
	fun `cells differing only in circuitBreakerCooldownSeconds render as separate rows`() {
		val short =
			runSnapshot(runId = "short-cooldown", arm = DispatcherArm.LLM_TOOL_CALLING, circuitBreakerCooldownSeconds = 15.0)
		val long =
			runSnapshot(runId = "long-cooldown", arm = DispatcherArm.LLM_TOOL_CALLING, circuitBreakerCooldownSeconds = 90.0)
		val report = aggregator.aggregate(listOf(short, long))
		val md = aggregator.renderMarkdown(listOf(report))

		val rows = hygieneSection(md).lines().filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }
		assertThat(rows.size).isEqualTo(2)
		assertThat(rows.any { it.contains("| 15.0 |") }).isTrue()
		assertThat(rows.any { it.contains("| 90.0 |") }).isTrue()
	}

	@Test
	fun `railway outcome figures render as n slash a, not zero, when never measured`() {
		val snap = runSnapshot(runId = "unmeasured", arm = DispatcherArm.LLM_TOOL_CALLING)
		val report = aggregator.aggregate(listOf(snap))
		val md = aggregator.renderMarkdown(listOf(report))

		val cells = tableRowCells(outcomesSection(md), DispatcherArm.LLM_TOOL_CALLING.name)
		// Indices 14..20: journeysCompleted, trainsEntered, trainsExited, maxConcurrentTrains,
		// blockTransitions, conflicts, failedReservations — RailwayOutcome.UNMEASURED, all null.
		// (Index 11 is the Example column, Issue #1333; 12 the Profile cell, #1587; 13 is Runs.)
		(14..20).forEach { idx -> assertThat(cells[idx]).isEqualTo("n/a") }
	}

	// ── Logged FATAL simulation exceptions (measurement-integrity fix for #834's C2 condition, renamed #913) ──

	@Test
	fun `a run with no fatal-exception scan renders n slash a in Per-Run Detail, not a bare zero`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "unscanned", loggedFatalSimExceptionCount = null)))
		val md = aggregator.renderMarkdown(listOf(report))

		val row = md.lines().first { it.startsWith("| ${DispatcherArm.RULE_BASED} | unscanned ") }
		assertThat(row).transform("ends with n/a") { it.trimEnd().endsWith("| n/a |") }.isTrue()
	}

	@Test
	fun `a run whose log was scanned clean renders zero in Per-Run Detail, not n slash a`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "clean", loggedFatalSimExceptionCount = 0L)))
		val md = aggregator.renderMarkdown(listOf(report))

		val row = md.lines().first { it.startsWith("| ${DispatcherArm.RULE_BASED} | clean ") }
		assertThat(row).transform("ends with 0") { it.trimEnd().endsWith("| 0 |") }.isTrue()
	}

	@Test
	fun `no run with a logged FATAL renders the reassuring message in the section, not a table`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "ok1", loggedFatalSimExceptionCount = 0L)))
		val md = aggregator.renderMarkdown(listOf(report))

		assertThat(md)
			.transform("contains heading") { it.contains("## Logged FATAL Simulation Exceptions") }
			.isTrue()
		assertThat(md)
			.transform("contains the no-FATAL message") { it.contains("No run recorded a FATAL `SimulationException`") }
			.isTrue()
	}

	@Test
	fun `a run with a logged FATAL is listed in the section with its count and first message`() {
		val flagged =
			runSnapshot(
				runId = "doomed",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				loggedFatalSimExceptionCount = 2L,
				loggedFatalSimExceptionFirstMessage = "SimulationException[FATAL]: pathToSemaphore null at time 12.5"
			)
		val clean = runSnapshot(runId = "ok2", loggedFatalSimExceptionCount = 0L)
		val report = aggregator.aggregate(listOf(flagged, clean))
		val md = aggregator.renderMarkdown(listOf(report))

		val section =
			md.substringAfter("## Logged FATAL Simulation Exceptions").substringBefore("## Per-Run Detail")
		assertThat(section).transform("lists the flagged run") { it.contains("| LLM_TOOL_CALLING | doomed | 2 |") }.isTrue()
		assertThat(section)
			.transform("includes the first message") { it.contains("pathToSemaphore null at time 12.5") }
			.isTrue()
		assertThat(section).transform("omits the clean run") { !it.contains("ok2") }.isTrue()
	}

	/** The "Logged FATAL Simulation Exceptions" section of [md], up to the next section. */
	private fun fatalSection(md: String): String =
		md.substringAfter("## Logged FATAL Simulation Exceptions").substringBefore("## Per-Run Detail")

	/**
	 * Issue #1296: the section counts FATAL runs per arm, and keeps the three states apart — a run
	 * with a FATAL, a run scanned clean, a run whose log was never scanned (absent, not zero).
	 */
	@Test
	fun `the FATAL section counts runs with a FATAL, runs scanned and runs not scanned per arm`() {
		val llm =
			aggregator.aggregate(
				listOf(
					runSnapshot(
						runId = "stalled1",
						arm = DispatcherArm.LLM_TOOL_CALLING,
						loggedFatalSimExceptionCount = 1L,
						loggedFatalSimExceptionFirstMessage = "SimulationException[FATAL]: path setup at time 202.0"
					),
					runSnapshot(
						runId = "stalled2",
						arm = DispatcherArm.LLM_TOOL_CALLING,
						loggedFatalSimExceptionCount = 3L,
						loggedFatalSimExceptionFirstMessage = "SimulationException[FATAL]: path setup at time 300.0"
					),
					runSnapshot(runId = "fine", arm = DispatcherArm.LLM_TOOL_CALLING, loggedFatalSimExceptionCount = 0L),
					runSnapshot(runId = "unscanned", arm = DispatcherArm.LLM_TOOL_CALLING)
				)
			)
		val control = aggregator.aggregate(listOf(runSnapshot(runId = "ctl", loggedFatalSimExceptionCount = 0L)))

		val section = fatalSection(aggregator.renderMarkdown(listOf(control, llm)))

		assertThat(section)
			.transform("has the per-arm header") {
				it.contains("| Arm | Runs | Runs with FATAL | Runs scanned | Runs not scanned |")
			}.isTrue()
		assertThat(tableRowCells(section, DispatcherArm.LLM_TOOL_CALLING.name))
			.isEqualTo(listOf(DispatcherArm.LLM_TOOL_CALLING.name, "4", "2", "3", "1"))
		assertThat(tableRowCells(section, DispatcherArm.RULE_BASED.name))
			.isEqualTo(listOf(DispatcherArm.RULE_BASED.name, "1", "0", "1", "0"))
	}

	@Test
	fun `the per-arm FATAL count is rendered even when no run recorded a FATAL`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "ok1", loggedFatalSimExceptionCount = 0L)))
		val section = fatalSection(aggregator.renderMarkdown(listOf(report)))

		assertThat(tableRowCells(section, DispatcherArm.RULE_BASED.name))
			.isEqualTo(listOf(DispatcherArm.RULE_BASED.name, "1", "0", "1", "0"))
	}

	@Test
	fun `an arm with no runs shows zero runs in the FATAL count, not a missing row`() {
		val empty = aggregator.aggregate(emptyList()).copy(arm = DispatcherArm.LLM_TOOL_CALLING)
		val section = fatalSection(aggregator.renderMarkdown(listOf(empty)))

		assertThat(tableRowCells(section, DispatcherArm.LLM_TOOL_CALLING.name))
			.isEqualTo(listOf(DispatcherArm.LLM_TOOL_CALLING.name, "0", "0", "0", "0"))
	}

	/** The stale-origin sub-section of the "Apply Failures" section of [md], up to the next section. */
	private fun staleOriginSection(md: String): String =
		md
			.substringAfter("### Stale-Origin Refusals After a Silent Non-Idle LLM Cycle")
			.substringBefore("## Author Attribution")

	/**
	 * Issue #1365: the stale-origin refusals that follow a silent non-idle LLM cycle are summed per
	 * arm, next to how many runs had one, how many runs measured the count and how many did not
	 * (a run JSON written before the field existed: absent, not zero).
	 */
	@Test
	fun `the stale-origin refusals after a silent cycle are counted per arm`() {
		val llm =
			aggregator.aggregate(
				listOf(
					runSnapshot(
						runId = "refused2",
						arm = DispatcherArm.LLM_TOOL_CALLING,
						staleOriginRefusalsAfterSilentCycle = 2L
					),
					runSnapshot(
						runId = "refused3",
						arm = DispatcherArm.LLM_TOOL_CALLING,
						staleOriginRefusalsAfterSilentCycle = 3L
					),
					runSnapshot(runId = "clean", arm = DispatcherArm.LLM_TOOL_CALLING, staleOriginRefusalsAfterSilentCycle = 0L),
					runSnapshot(runId = "old", arm = DispatcherArm.LLM_TOOL_CALLING)
				)
			)
		val control = aggregator.aggregate(listOf(runSnapshot(runId = "ctl", staleOriginRefusalsAfterSilentCycle = 0L)))

		val section = staleOriginSection(aggregator.renderMarkdown(listOf(control, llm)))

		assertThat(section)
			.transform("has the per-arm header") {
				it.contains("| Arm | Runs | Refusals | Runs with a refusal | Runs measured | Runs not measured |")
			}.isTrue()
		assertThat(tableRowCells(section, DispatcherArm.LLM_TOOL_CALLING.name))
			.isEqualTo(listOf(DispatcherArm.LLM_TOOL_CALLING.name, "4", "5", "2", "3", "1"))
		assertThat(tableRowCells(section, DispatcherArm.RULE_BASED.name))
			.isEqualTo(listOf(DispatcherArm.RULE_BASED.name, "1", "0", "0", "1", "0"))
	}

	@Test
	fun `an arm whose runs never measured stale-origin refusals shows n-a, not zero`() {
		val report =
			aggregator.aggregate(listOf(runSnapshot(runId = "old", arm = DispatcherArm.LLM_TOOL_CALLING)))
		val section = staleOriginSection(aggregator.renderMarkdown(listOf(report)))

		assertThat(tableRowCells(section, DispatcherArm.LLM_TOOL_CALLING.name))
			.isEqualTo(listOf(DispatcherArm.LLM_TOOL_CALLING.name, "1", "n/a", "n/a", "0", "1"))
	}

	/** The skipped NEXT SECTION offers section of [md], up to the next section. */
	private fun skippedOfferSection(md: String): String =
		md
			.substringAfter("## Skipped NEXT SECTION Offers")
			.substringBefore("## Latency")

	/**
	 * Issue #1302: the skipped NEXT SECTION offers of fallback-skipping LLM cycles are summed per
	 * arm next to the offered total; a run JSON written before schema 12 is "not measured", never 0.
	 */
	@Test
	fun `the skipped NEXT SECTION offers are counted per arm`() {
		val llm =
			aggregator.aggregate(
				listOf(
					runSnapshot(
						runId = "skip1",
						arm = DispatcherArm.LLM_TOOL_CALLING,
						skippedNextSectionOffers = 1L,
						offeredNextSectionHops = 4L,
						skippedNextSectionOffersStandingAtSignal = 1L,
						longestSkippedOfferStreakCycles = 1L,
						longestSkippedOfferStreakSimSeconds = 0.0
					),
					runSnapshot(
						runId = "skip2",
						arm = DispatcherArm.LLM_TOOL_CALLING,
						skippedNextSectionOffers = 2L,
						offeredNextSectionHops = 6L,
						skippedNextSectionOffersStandingAtSignal = 2L,
						longestSkippedOfferStreakCycles = 2L,
						longestSkippedOfferStreakSimSeconds = 7.5
					),
					runSnapshot(runId = "old", arm = DispatcherArm.LLM_TOOL_CALLING)
				)
			)

		val section = skippedOfferSection(aggregator.renderMarkdown(listOf(llm)))

		assertThat(section)
			.transform("says what an accepted request is") {
				it.contains(
					"accepted when the `request_route` tool emitted it for that train " +
						"(any target, whatever the apply outcome)"
				)
			}.isTrue()
		assertThat(section)
			.transform("has the per-arm header") {
				it.contains(
					"| Arm | Runs | Offered hops | Skipped offers | Skipped standing at a signal | " +
						"Runs with a skip | Longest streak (cycles) | Longest streak (sim s) | Runs measured |"
				)
			}.isTrue()
		assertThat(tableRowCells(section, DispatcherArm.LLM_TOOL_CALLING.name))
			.isEqualTo(listOf(DispatcherArm.LLM_TOOL_CALLING.name, "3", "10", "3", "3", "2", "2", "7.5", "2", "1"))
	}

	@Test
	fun `an arm whose runs never measured skipped offers shows n-a, not zero`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "ctl")))
		val section = skippedOfferSection(aggregator.renderMarkdown(listOf(report)))

		assertThat(tableRowCells(section, DispatcherArm.RULE_BASED.name))
			.isEqualTo(listOf(DispatcherArm.RULE_BASED.name, "1", "n/a", "n/a", "n/a", "n/a", "n/a", "n/a", "0", "1"))
	}

	@Test
	fun `repair-success rate is marked as having no live producer, not presented as a bare measurement`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "repair1")))
		val md = aggregator.renderMarkdown(listOf(report))
		assertThat(md).transform("mentions no live producer") { it.contains("no live producer") }.isTrue()
	}

	@Test
	fun `Parameter Sweep legend distinguishes invalid-action rate from invalidOutputRate and cites #906`() {
		val report = aggregator.aggregate(listOf(runSnapshot(runId = "legend1")))
		val md = aggregator.renderMarkdown(listOf(report))

		assertThat(md).transform("mentions invalidOutputRate for contrast") { it.contains("invalidOutputRate") }.isTrue()
		assertThat(md).transform("mentions trainsExited ranking rationale") { it.contains("trainsExited") }.isTrue()
		assertThat(md).transform("cites issue #906") { it.contains("#906") }.isTrue()
	}

	@Test
	fun `Parameter Sweep ranks cells by trainsExited, not journeysCompleted`() {
		// "loser" has the higher journeysCompleted but the lower (real) trainsExited — #906's ruling
		// is precisely that ranking on journeysCompleted would put it first, which is the miscount
		// the ruling forbids: journeysCompleted can credit a journey to a train that never moved.
		val loser =
			runSnapshot(
				runId = "loser",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				temperature = 0.1,
				railwayOutcome = RailwayOutcome(journeysCompleted = 50L, trainsExited = 1L)
			)
		val winner =
			runSnapshot(
				runId = "winner",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				temperature = 0.9,
				railwayOutcome = RailwayOutcome(journeysCompleted = 2L, trainsExited = 10L)
			)
		val report = aggregator.aggregate(listOf(loser, winner))
		val md = aggregator.renderMarkdown(listOf(report))
		val rows = outcomesSection(md).lines().filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING}") }

		assertThat(rows.size).isEqualTo(2)
		val winnerIdx = rows.indexOfFirst { it.contains("| 0.9 |") }
		val loserIdx = rows.indexOfFirst { it.contains("| 0.1 |") }
		assertThat(winnerIdx < loserIdx).isTrue()
	}

	@Test
	fun `Parameter Sweep with zero runs renders both tables without throwing`() {
		val emptyArmReport = aggregator.aggregate(emptyList())
		val md = aggregator.renderMarkdown(listOf(emptyArmReport))

		assertThat(md).transform("contains Decision Hygiene") { md.contains("### Decision Hygiene") }.isTrue()
		assertThat(md).transform("contains Railway Outcomes") { md.contains("### Railway Outcomes") }.isTrue()
		assertThat(md).transform("railway figures fall back to n/a") { outcomesSection(md).contains("n/a") }.isTrue()
	}

	// ── Issue #1333: one cell per (parameters, example) ─────────────────────────

	@Test
	fun `two examples with equal parameters give two rows in Decision Hygiene and Railway Outcomes`() {
		val shunting =
			listOf(
				runSnapshot(
					runId = "s1",
					example = ExampleNames.SHUNTING_LOOP,
					railwayOutcome = RailwayOutcome(trainsExited = 11L)
				),
				runSnapshot(runId = "s2", example = ExampleNames.SHUNTING_LOOP, railwayOutcome = RailwayOutcome(trainsExited = 11L))
			)
		val cerveny =
			runSnapshot(runId = "c1", example = ExampleNames.CERVENY_UJEZD, railwayOutcome = RailwayOutcome(trainsExited = 17L))
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(shunting + cerveny)))

		for ((table, section) in listOf("hygiene" to hygieneSection(md), "outcomes" to outcomesSection(md))) {
			val rows = section.lines().filter { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
			assertThat(rows.size, "$table rows").isEqualTo(2)
			val byExample = rows.map { row -> rowCells(row) }.associateBy { it[EXAMPLE_COLUMN] }
			assertThat(byExample.keys, "$table examples")
				.isEqualTo(setOf(ExampleNames.SHUNTING_LOOP, ExampleNames.CERVENY_UJEZD))
			assertThat(byExample.getValue(ExampleNames.SHUNTING_LOOP)[PROFILE_COLUMN + 1], "$table shuntingLoop runs")
				.isEqualTo("2")
			assertThat(byExample.getValue(ExampleNames.CERVENY_UJEZD)[PROFILE_COLUMN + 1], "$table cervenyUjezd runs")
				.isEqualTo("1")
		}
		// Each cell is ranked by its own trainsExited sum: shuntingLoop's 22 (2 x 11) above cervenyUjezd's 17.
		val outcomeRows = outcomesSection(md).lines().filter { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
		assertThat(rowCells(outcomeRows.first())[EXAMPLE_COLUMN]).isEqualTo(ExampleNames.SHUNTING_LOOP)
	}

	@Test
	fun `the Example column follows the parameter columns in both sweep tables`() {
		val md =
			aggregator.renderMarkdown(
				listOf(aggregator.aggregate(listOf(runSnapshot(example = ExampleNames.SHUNTING_LOOP))))
			)

		for (section in listOf(hygieneSection(md), outcomesSection(md))) {
			val header = section.lines().first { it.startsWith("| Arm ") }
			assertThat(rowCells(header)[EXAMPLE_COLUMN]).isEqualTo("Example")
		}
	}

	@Test
	fun `a run without an example reads as unnamed in the sweep tables`() {
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(runSnapshot(example = null)))))

		val cells = tableRowCells(outcomesSection(md), DispatcherArm.RULE_BASED.name)
		assertThat(cells[EXAMPLE_COLUMN]).isEqualTo("(unnamed)")
	}

	@Test
	fun `cells with equal parameters and equal exits are ordered by example, unnamed last`() {
		val exits = RailwayOutcome(trainsExited = 5L)
		val runs =
			listOf(
				runSnapshot(runId = "u1", example = null, railwayOutcome = exits),
				runSnapshot(runId = "s1", example = ExampleNames.SHUNTING_LOOP, railwayOutcome = exits),
				runSnapshot(runId = "c1", example = ExampleNames.CERVENY_UJEZD, railwayOutcome = exits)
			)
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(runs)))

		val expected = listOf(ExampleNames.CERVENY_UJEZD, ExampleNames.SHUNTING_LOOP, "(unnamed)")
		for (section in listOf(hygieneSection(md), outcomesSection(md), performanceSection(md))) {
			val examples =
				section
					.lines()
					.filter { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
					.map { rowCells(it)[EXAMPLE_COLUMN] }
			assertThat(examples).isEqualTo(expected)
		}
	}

	@Test
	fun `a blank example reads as unnamed and shares the cell of a run without one`() {
		val runs =
			listOf(
				runSnapshot(runId = "b1", example = " "),
				runSnapshot(runId = "n1", example = null)
			)
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(runs)))

		val rows = outcomesSection(md).lines().filter { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
		assertThat(rows.size, "one cell").isEqualTo(1)
		assertThat(rowCells(rows.single())[EXAMPLE_COLUMN]).isEqualTo("(unnamed)")
		assertThat(rowCells(rows.single())[PROFILE_COLUMN + 1], "runs").isEqualTo("2")
	}

	@Test
	fun `an example containing a pipe is escaped and keeps every sweep row intact`() {
		val example = "odd|name.xml"
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(runSnapshot(example = example)))))

		for ((section, columns) in listOf(
			hygieneSection(md) to 26,
			outcomesSection(md) to 26,
			performanceSection(md) to 22
		)) {
			val row = section.lines().first { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
			assertThat(row).contains("| odd\\|name.xml |")
			assertThat(row.split(Regex("(?<!\\\\)\\|")).size - 2, "columns").isEqualTo(columns)
		}
	}

	@Test
	fun `Arm Comparison still pools the examples of an arm`() {
		val runs =
			listOf(
				runSnapshot(runId = "s1", example = ExampleNames.SHUNTING_LOOP),
				runSnapshot(runId = "c1", example = ExampleNames.CERVENY_UJEZD)
			)
		val reports = aggregator.aggregateByArm(runs)
		val md = aggregator.renderMarkdown(reports)

		val armRow =
			md
				.substringAfter("## Arm Comparison")
				.substringBefore("## ")
				.lines()
				.first { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
		assertThat(rowCells(armRow)[1], "pooled run count").isEqualTo("2")
	}

	@Test
	fun `a pooled cell that passed the gate shows a failing row per example after the split`() {
		// The headline reader-visible change of Issue #1333: ten runs split 5/5 over two examples. The
		// pooled Arm Comparison row saw ten passing runs; each split Parameter Sweep row holds only
		// five, below the gate's 10-run minimum, so both fail while the pooled row would have passed.
		val runs =
			(1..5).map { runSnapshot(runId = "s$it", example = ExampleNames.SHUNTING_LOOP) } +
				(1..5).map { runSnapshot(runId = "c$it", example = ExampleNames.CERVENY_UJEZD) }
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(runs)))

		val rows = hygieneSection(md).lines().filter { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
		assertThat(rows.size, "one row per example").isEqualTo(2)
		for (row in rows) {
			assertThat(rowCells(row)[PROFILE_COLUMN + 1], "own run count").isEqualTo("5")
			assertThat(rowCells(row), "gate of a split cell").contains("❌ FAIL")
		}
		// The pooled gate the reader compares against still sees all ten runs.
		val armRow =
			md
				.substringAfter("## Arm Comparison")
				.substringBefore("## ")
				.lines()
				.first { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
		assertThat(rowCells(armRow)[1], "pooled run count").isEqualTo("10")
	}

	// ── Issue #1587: the recorded model profile is part of the cell ─────────────

	/**
	 * Fix round 2 (Copilot thread FI, #1587): two runs with equal [RunParameters] that declared different model
	 * profiles never ran one configuration — their `think`, breaker and idle-bound values differ — so pooling them
	 * reported medians of a configuration that was never run, the #847 shape again one level down.
	 */
	@Test
	fun `runs that differ only in their recorded model profile are separate cells`() {
		val alpha =
			runSnapshot(runId = "a", example = ExampleNames.SHUNTING_LOOP)
				.copy(modelProfile = ModelProfileRecord("qwen:1", modelfileSha256 = null, numPredict = null, profileId = "alpha"))
		val beta =
			runSnapshot(runId = "b", example = ExampleNames.SHUNTING_LOOP)
				.copy(modelProfile = ModelProfileRecord("qwen:1", modelfileSha256 = null, numPredict = null, profileId = "beta"))
		val alphaTuned =
			runSnapshot(runId = "c", example = ExampleNames.SHUNTING_LOOP)
				.copy(
					modelProfile =
						ModelProfileRecord(
							tag = "qwen:1",
							modelfileSha256 = null,
							numPredict = null,
							profileId = "alpha",
							profileOverrides = listOf("temperature")
						)
				)
		val unrecorded = runSnapshot(runId = "d", example = ExampleNames.SHUNTING_LOOP)
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(alpha, beta, alphaTuned, unrecorded))))

		val rows = hygieneSection(md).lines().filter { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }

		assertThat(rows.size, "one cell per recorded profile, the unrecorded runs pooled").isEqualTo(4)
		assertThat(
			rows.map { rowCells(it)[PROFILE_COLUMN] },
			name = "the Profile cell names the id, the overrides and the absence"
		).isEqualTo(listOf("alpha", "alpha [+temperature]", "beta", "-"))
	}

	@Test
	fun `the Profile column follows the Example column in every sweep table`() {
		val md =
			aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(runSnapshot(example = ExampleNames.SHUNTING_LOOP)))))

		for (section in listOf(hygieneSection(md), outcomesSection(md), performanceSection(md))) {
			val header = section.lines().first { it.startsWith("| Arm ") }
			assertThat(rowCells(header)[EXAMPLE_COLUMN + 1], "the header cell").isEqualTo("Profile")
		}
	}

	@Test
	fun `a recorded cell with overrides shows the sorted override keys joined`() {
		val tuned =
			runSnapshot(runId = "t", example = ExampleNames.SHUNTING_LOOP)
				.copy(
					modelProfile =
						ModelProfileRecord(
							tag = "qwen:1",
							modelfileSha256 = null,
							numPredict = null,
							profileId = "alpha",
							profileOverrides = listOf("idleBoundSimSeconds", "model", "temperature")
						)
				)
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(tuned))))

		val labelRow =
			hygieneSection(md)
				.lines()
				.first { it.startsWith("| ${DispatcherArm.RULE_BASED} ") }
		val label = rowCells(labelRow)[PROFILE_COLUMN]
		assertThat(label, "the sorted override keys joined").isEqualTo("alpha [+idleBoundSimSeconds, +model, +temperature]")
	}

	// ── Issue #1479: a scripted run never counts in an LLM campaign ─────────────

	@Test
	fun `a scripted run with an LLM arm is not counted in that arm's report`() {
		val llm = DispatcherArm.LLM_TOOL_CALLING
		val llmRun = runSnapshot(runId = "llm", arm = llm, model = "qwen")
		val explicitLlmRun =
			runSnapshot(runId = "llm-explicit", arm = llm, model = "qwen")
				.copy(commandSource = CommandSource(CommandSourceKind.LLM, "qwen"))
		val scripted =
			runSnapshot(runId = "scripted", arm = llm)
				.copy(commandSource = CommandSource(CommandSourceKind.SCRIPTED, "perfect-dispatcher"))

		val report = aggregator.aggregateByArm(listOf(llmRun, explicitLlmRun, scripted)).single { it.arm == llm }

		assertThat(report.runCount).isEqualTo(2)
		assertThat(report.snapshots.map { it.runId }).isEqualTo(listOf("llm", "llm-explicit"))
	}

	@Test
	fun `an LLM arm report of scripted runs only is empty and keeps its arm`() {
		val scripted =
			runSnapshot(runId = "scripted", arm = DispatcherArm.LLM_CONSTRAINED_JSON)
				.copy(commandSource = CommandSource(CommandSourceKind.SCRIPTED, "perfect-dispatcher"))

		val report = aggregator.aggregate(listOf(scripted))

		assertThat(report.runCount).isEqualTo(0)
		assertThat(report.arm).isEqualTo(DispatcherArm.LLM_CONSTRAINED_JSON)
		assertThat(report.gatePassed).isFalse()
	}

	@Test
	fun `the rule-based arm keeps its runs whatever their command source`() {
		val control =
			runSnapshot(runId = "control", arm = DispatcherArm.RULE_BASED)
				.copy(commandSource = CommandSource(CommandSourceKind.SCRIPTED, "x"))

		val report = aggregator.aggregate(listOf(control))

		assertThat(report.runCount).isEqualTo(1)
	}

	/** The Latency section of [md], up to the next section. */
	private fun latencySection(md: String): String = md.substringAfter("## Latency").substringBefore("\n## ")

	/**
	 * Since #1413 an empty plan (`EMPTY_UNPARSEABLE`) and an open breaker (`CIRCUIT_OPEN`) are also
	 * `TIMEOUT_NOOP` ticks; the Deadline misses column counts only `timeoutNoOpByCause[DEADLINE_MISS]`.
	 */
	@Test
	fun `the deadline misses count only DEADLINE_MISS ticks, not every TIMEOUT_NOOP tick`() {
		val base = runSnapshot(runId = "mixed", arm = DispatcherArm.LLM_TOOL_CALLING)
		val mixed =
			base.copy(
				totalTicks = base.totalTicks + 3L,
				ticksByOutcome = base.ticksByOutcome + (TickOutcome.TIMEOUT_NOOP.name to 3L),
				timeoutNoOpByCause =
					base.timeoutNoOpByCause +
						mapOf(
							TimeoutNoOpCause.DEADLINE_MISS.name to 1L,
							TimeoutNoOpCause.EMPTY_UNPARSEABLE.name to 1L,
							TimeoutNoOpCause.CIRCUIT_OPEN.name to 1L
						)
			)
		val section = latencySection(aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(mixed)))))

		assertThat(tableRowCells(section, DispatcherArm.LLM_TOOL_CALLING.name).last()).isEqualTo("1")
	}

	@Test
	fun `an empty-plan or open-breaker tick alone counts no deadline miss`() {
		listOf(TimeoutNoOpCause.EMPTY_UNPARSEABLE, TimeoutNoOpCause.CIRCUIT_OPEN).forEach { cause ->
			val base = runSnapshot(runId = "only-$cause", arm = DispatcherArm.LLM_TOOL_CALLING)
			val snapshot =
				base.copy(
					totalTicks = base.totalTicks + 1L,
					ticksByOutcome = base.ticksByOutcome + (TickOutcome.TIMEOUT_NOOP.name to 1L),
					timeoutNoOpByCause = base.timeoutNoOpByCause + (cause.name to 1L)
				)
			val section = latencySection(aggregator.renderMarkdown(listOf(aggregator.aggregate(listOf(snapshot)))))

			assertThat(tableRowCells(section, DispatcherArm.LLM_TOOL_CALLING.name).last(), cause.name).isEqualTo("0")
		}
	}

	// ── Helpers ──────────────────────────────────────────────────────────────

	/**
	 * Extracts the data row for [armPrefix] from a single Parameter Sweep table [section] (the
	 * text between one `###` heading and the next), split into trimmed cell values with the
	 * leading/trailing empty cells (from the outer `|`) dropped.
	 */
	private fun tableRowCells(
		section: String,
		armPrefix: String
	): List<String> {
		val line = section.lines().first { it.startsWith("| $armPrefix ") }
		return rowCells(line)
	}

	/** The trimmed cells of one Markdown table [line], without the empty cells of its outer `|`. */
	private fun rowCells(line: String): List<String> =
		line
			.split("|")
			.drop(1)
			.dropLast(1)
			.map { it.trim() }

	private fun hygieneSection(md: String): String =
		md.substringAfter("### Decision Hygiene").substringBefore("### Railway Outcomes")

	/** The Performance table (Issue #1306) and the budget lines after it. */
	private fun performanceSection(md: String): String = md.substringAfter("### Performance")

	/** The Railway Outcomes table alone: the Performance table (Issue #1306) follows it. */
	private fun outcomesSection(md: String): String =
		md.substringAfter("### Railway Outcomes").substringBefore("### Performance")

	private companion object {
		/** Index of the Example cell (Issue #1333): it follows the 11 parameter-identity cells. */
		const val EXAMPLE_COLUMN = 11

		/** Index of the Profile cell (Issue #1587): it follows the Example cell. */
		const val PROFILE_COLUMN = EXAMPLE_COLUMN + 1
	}
}
