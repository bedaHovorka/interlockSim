/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialNetwork
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialRun
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** The pass rules of the acceptance test in one place (Issue #1631), each at its #1445 bar, pass and fail. */
@DisplayName("#1631 — the acceptance pass rules")
class AcceptanceRulesTest {
	private fun outcome(
		legal: Boolean = true,
		corrected: Boolean? = null,
		turns: Int = 2,
		endedWithText: Boolean = true,
		answerParsed: Boolean? = null,
		calls: Int = 1,
		leaks: List<String> = emptyList(),
		thinkingCalls: List<String> = emptyList()
	) = TrialOutcome(
		id = "t",
		cell = "c",
		item = TrialItem.L1,
		corpus = "x",
		targetTool = "set_route",
		step = 1,
		trafficSeed = 0,
		messageSha256 = "h",
		calls = List(calls) { JudgedCall("set_route", emptyMap(), legal, schemaValid = true) },
		injected = false,
		correctedAfterDenial = corrected,
		turns = turns,
		endedWithText = endedWithText,
		answerParsed = answerParsed,
		facts = listOf(OllamaCallFacts(leaks = leaks, thinkingCalls = thinkingCalls))
	)

	@Test
	fun `the bars are 19 and 18 of 20 and scale to smaller sets`() {
		assertThat(AcceptanceRules.scaledBar(AcceptanceRules.L1_LEGAL_BAR, 20)).isEqualTo(19)
		assertThat(AcceptanceRules.scaledBar(AcceptanceRules.L2_CORRECTED_BAR, 20)).isEqualTo(18)
		assertThat(AcceptanceRules.scaledBar(AcceptanceRules.L1_LEGAL_BAR, 1)).isEqualTo(1)
	}

	@Test
	fun `L1 reports the calls written in the thinking and does not fail on them`() {
		val set = List(19) { outcome() } + outcome(thinkingCalls = listOf("set_route", "approve_train"))

		val line = AcceptanceRules.l1("c", "x", "set_route", set, false, 20)

		assertThat(line.verdict).isEqualTo(Verdict.PASS)
		assertThat(line.figure).contains("0 leaked, 2 written in thinking")
	}

	@Test
	fun `L1 passes at 19 of 20 legal and fails at 18 or with one leak`() {
		val pass = List(19) { outcome() } + outcome(legal = false)
		val fail = List(18) { outcome() } + List(2) { outcome(legal = false) }
		val leaked = List(19) { outcome() } + outcome(leaks = listOf("set_route"))

		assertThat(AcceptanceRules.l1("c", "x", "set_route", pass, false, 20).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.l1("c", "x", "set_route", fail, false, 20).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.l1("c", "x", "set_route", leaked, false, 20).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.l1("c", "x", "set_route", pass, true, 20).verdict).isEqualTo(Verdict.VOID)
	}

	@Test
	fun `L2 passes at 18 of 20 corrected and fails at 17`() {
		val pass = List(18) { outcome(corrected = true) } + List(2) { outcome(corrected = false) }
		val fail = List(17) { outcome(corrected = true) } + List(3) { outcome(corrected = false) }

		assertThat(AcceptanceRules.l2("c", "x", pass, false, 20).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.l2("c", "x", fail, false, 20).verdict).isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `a set with fewer finished trials than planned is not measured and its bar scales on the planned n`() {
		val line = AcceptanceRules.l1("c", "x", "set_route", List(1) { outcome() }, false, 20)

		assertThat(line.verdict).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(line.figure).contains("1/20 finished")
		assertThat(line.rule).contains("19/20")
		assertThat(AcceptanceRules.l2("c", "x", List(17) { outcome(corrected = true) }, false, 20).verdict)
			.isEqualTo(Verdict.NOT_MEASURED)
		assertThat(AcceptanceRules.l3("c", "x", emptyList(), false, 20).verdict).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(AcceptanceRules.l3("c", "x", emptyList(), true, 20).verdict).isEqualTo(Verdict.VOID)
	}

	@Test
	fun `L3 needs exactly 3 schema-valid calls then a text end within 5 turns, or one parsed plan of exactly 3 actions`() {
		val three = { turns: Int -> outcome(turns = turns, calls = 3) }
		assertThat(AcceptanceRules.l3("c", "x", List(20) { three(5) }, false, 20).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.l3("c", "x", List(19) { three(4) } + three(6), false, 20).verdict)
			.isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.l3Cycle(outcome(calls = 0, turns = 1)), name = "Done with zero calls").isFalse()
		assertThat(AcceptanceRules.l3Cycle(outcome(calls = 2, turns = 3)), name = "two calls").isFalse()
		assertThat(AcceptanceRules.l3Cycle(outcome(calls = 4, turns = 5)), name = "four calls").isFalse()
		assertThat(AcceptanceRules.l3Cycle(outcome(calls = 3, endedWithText = false)), name = "no text end").isFalse()
		assertThat(AcceptanceRules.l3Cycle(outcome(answerParsed = true, calls = 3, turns = 1))).isTrue()
		assertThat(AcceptanceRules.l3Cycle(outcome(answerParsed = true, calls = 4, turns = 1)), name = "4 actions").isFalse()
		assertThat(AcceptanceRules.l3Cycle(outcome(answerParsed = true, calls = 2, turns = 1))).isFalse()
		assertThat(AcceptanceRules.l3Cycle(outcome(answerParsed = false, calls = 3, turns = 1))).isFalse()
		assertThat(
			AcceptanceRules.l3Cycle(outcome(answerParsed = true, calls = 3, turns = 1, endedWithText = false)),
			name = "cut plan"
		).isFalse()
	}

	@Test
	fun `a text end is a parsed reply with no tool call, non-blank content and done_reason stop`() {
		val reply = { content: String, reason: String, calls: String ->
			"""{"message":{"role":"assistant","content":"$content"$calls},"done":true,"done_reason":"$reason"}"""
		}
		val call = ""","tool_calls":[{"function":{"name":"no_op","arguments":{}}}]"""

		assertThat(V2TrialRun.isTextEnd(reply("Done.", "stop", ""))).isTrue()
		assertThat(V2TrialRun.isTextEnd(reply("Done.", "length", "")), name = "cut").isFalse()
		assertThat(V2TrialRun.isTextEnd(reply(" ", "stop", "")), name = "empty").isFalse()
		assertThat(V2TrialRun.isTextEnd(reply("Done.", "stop", call)), name = "tool call").isFalse()
		assertThat(V2TrialRun.isTextEnd("{}"), name = "malformed").isFalse()
	}

	@Test
	fun `item 6 fails on one call at num_ctx, passes below it, and is not measured with an unmeasured call`() {
		val below = listOf(OllamaCallFacts(promptEvalCount = 16_000, evalCount = 383))
		val at = below + OllamaCallFacts(promptEvalCount = 16_000, evalCount = 384)
		val unmeasured = below + OllamaCallFacts(promptEvalCount = 16_000)

		assertThat(AcceptanceRules.contextFits("c", below, 16_384).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.contextFits("c", at, 16_384).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.contextFits("c", at + unmeasured, 16_384).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.contextFits("c", unmeasured, 16_384).verdict).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(AcceptanceRules.contextFits("c", unmeasured, 16_384).figure).contains("1 without both counters")
		assertThat(AcceptanceRules.contextFits("c", emptyList(), 16_384).verdict).isEqualTo(Verdict.NOT_MEASURED)
	}

	@Test
	fun `item 7 passes with 0 runaways in 200 calls over 100 cycles and fails on one runaway`() {
		val cycle = { reason: String ->
			List(2) { OllamaCallFacts(evalCount = 100, evalMs = 1000.0, wallMs = 500.0, doneReason = reason) }
		}
		val clean = AcceptanceRules.perfFigures(List(100) { cycle("stop") })
		val runaway = AcceptanceRules.perfFigures(List(99) { cycle("stop") } + listOf(cycle("length")))
		val short = AcceptanceRules.perfFigures(List(99) { cycle("stop") })

		assertThat(clean.decodeTokensPerSecond).isEqualTo(100.0)
		assertThat(clean.cycleWallP95Ms).isEqualTo(1000.0)
		assertThat(AcceptanceRules.perf("c", clean, 8192).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.perf("c", runaway, 8192).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.perf("c", short, 8192).verdict).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(AcceptanceRules.perf("c", clean, null).verdict).isEqualTo(Verdict.NOT_MEASURED)
	}

	@Test
	fun `item 8 needs 3 runs and each must end NATURAL_COMPLETION - a stall, an idle stop or an abort fails the cell`() {
		val ok = List(3) { AcceptanceRules.WiredRun("r$it", "NATURAL_COMPLETION") }

		assertThat(AcceptanceRules.wired("c", ok).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.wired("c", ok.take(2)).verdict).isEqualTo(Verdict.FAIL)
		// The ruled bar is exactly 3 wired runs: a larger grid is a run-file error, never more evidence.
		assertThat(
			AcceptanceRules.wired("c", ok + AcceptanceRules.WiredRun("r3", "NATURAL_COMPLETION")).verdict
		).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.wired("c", ok + ok + ok).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.wired("c", ok.take(2) + AcceptanceRules.WiredRun("x", "TIMEOUT_ABORT")).verdict)
			.isEqualTo(Verdict.FAIL)
		assertThat(
			AcceptanceRules.wired("c", ok.take(2) + AcceptanceRules.WiredRun("x", null)).verdict
		).isEqualTo(Verdict.FAIL)
		listOf("DISPATCHER_IDLE", "TERMINATED_EARLY", "STARVED", "MANUAL_STOP").forEach { early ->
			val line = AcceptanceRules.wired("c", ok.take(2) + AcceptanceRules.WiredRun("x", early))
			assertThat(line.verdict, name = early).isEqualTo(Verdict.FAIL)
			assertThat(line.figure, name = early).contains("2/3 runs ended NATURAL_COMPLETION")
		}
	}

	@Test
	fun `the run file names profile ids only - a sampling value does not load`() {
		val text =
			"""{"profiles":["thinkingcap-qwen-dispatcher"],"toolModes":["INLINED_TOOL_CALLS"],""" +
				""""baseToolMode":"INLINED_TOOL_CALLS","temperature":0.6}"""

		assertFailure { AcceptanceRunFile.parse(text) }.messageContains("temperature")
	}

	@Test
	fun `a run without JSON_PLAN is valid and a cell that does not load is refused`() {
		val profile = "thinkingcap-qwen-dispatcher"
		val qwen = "qwen25-7b-instruct"
		val inlined = ToolMode.INLINED_TOOL_CALLS
		val praha = mapOf(profile to listOf(TrialNetwork.PRAHA_LOW_TRAFFIC.example))
		val reserve = mapOf(profile to ProfileOverride(numCtx = 20_480L))

		fun run(
			modes: List<ToolMode>,
			base: ToolMode,
			perfCycles: Int = 100
		) = AcceptanceRunFile(
			listOf(profile),
			modes,
			base,
			praha,
			reserve,
			perfCycles = perfCycles
		)
		run(listOf(inlined, ToolMode.NATIVE_TOOL_RESULTS), inlined).check()

		assertFailure {
			AcceptanceRunFile(
				listOf(qwen),
				listOf(ToolMode.JSON_PLAN),
				ToolMode.JSON_PLAN,
				mapOf(qwen to listOf(TrialNetwork.CERVENY_UJEZD.example))
			).check()
		}.messageContains("does not load")
		assertFailure { run(listOf(inlined), inlined, perfCycles = 50).check() }.messageContains("perfCycles")
		assertFailure {
			AcceptanceRunFile(
				listOf(qwen),
				listOf(inlined),
				inlined,
				mapOf(qwen to listOf(TrialNetwork.CERVENY_UJEZD.example))
			).check()
		}.messageContains("V2 only")
	}

	@Test
	fun `a JSON_PLAN cell on a V1-shipped profile loads when the R47 variant override selects V2`() {
		val qwen = "qwen25-7b-instruct"
		val run =
			AcceptanceRunFile(
				listOf(qwen),
				listOf(ToolMode.INLINED_TOOL_CALLS, ToolMode.JSON_PLAN),
				ToolMode.INLINED_TOOL_CALLS,
				mapOf(qwen to listOf(TrialNetwork.CERVENY_UJEZD.example)),
				mapOf(qwen to ProfileOverride(promptVariant = PromptVariant.V2))
			)

		// The variant applies before the tool mode, like the production resolver: a copy that carries the mode
		// first would still run the V1 variant and refuse to load (Issue #1737).
		run.check()
		val json = run.cells.single { it.toolMode == ToolMode.JSON_PLAN }
		assertThat(json.profileOverrides).isEqualTo(listOf("promptVariant"))
		assertThat(json.profile().promptVariant).isEqualTo(PromptVariant.V2)
		assertThat(json.profile().toolMode).isEqualTo(ToolMode.JSON_PLAN)
	}

	@Test
	fun `the station seed map is checked and the grid lists are unique`() {
		val profile = "thinkingcap-qwen-dispatcher"
		val station = TrialNetwork.CERVENY_UJEZD.example
		val seed =
			AcceptanceRunFile(
				listOf(profile),
				listOf(ToolMode.INLINED_TOOL_CALLS),
				ToolMode.INLINED_TOOL_CALLS,
				mapOf(profile to listOf(station)),
				mapOf(profile to ProfileOverride(numCtx = 20_480L))
			)

		// An explicitly empty per-station list overrides the fallback (an elvis cannot recover it) but no run
		// can start on it: it is refused here, not thrown at the first run (Issue #1737).
		assertFailure { seed.copy(trafficSeedsByStation = mapOf(station to emptyList())).check() }
			.messageContains("empty list of traffic seeds")
		// A misspelled station name must not silently fall back to the global seeds and drop #1725's seeds.
		assertFailure {
			seed
				.copy(
					trafficSeedsByStation = mapOf(TrialNetwork.SHUNTING_LOOP_AI.example to listOf(0L))
				).check()
		}.messageContains("which no profile of the run file runs")
		// Duplicate entries make colliding cell and trial ids (aiSweep resumes by id): refused, not deduped.
		assertFailure { seed.copy(profiles = listOf(profile, profile)).check() }.messageContains("twice")
		assertFailure { seed.copy(toolModes = listOf(ToolMode.INLINED_TOOL_CALLS, ToolMode.INLINED_TOOL_CALLS)).check() }
			.messageContains("twice")
		assertFailure { seed.copy(stations = mapOf(profile to listOf(station, station))).check() }
			.messageContains("twice")
		// Item 8 holds exactly 3 wired runs per cell at record time, and check refuses a grid that expands past 3.
		assertFailure { seed.copy(trafficSeeds = listOf(0L, 1L)).check() }.messageContains("expands to 6 runs")
	}

	@Test
	fun `two models get a base cell each`() {
		val cervenyUjezd = TrialNetwork.CERVENY_UJEZD.example
		val run =
			AcceptanceRunFile(
				listOf("thinkingcap-qwen-dispatcher", "thinkingcap-qwen-dispatcher-b"),
				listOf(ToolMode.INLINED_TOOL_CALLS),
				ToolMode.INLINED_TOOL_CALLS,
				mapOf(
					"thinkingcap-qwen-dispatcher" to listOf(cervenyUjezd),
					"thinkingcap-qwen-dispatcher-b" to listOf(cervenyUjezd)
				)
			)

		assertThat(run.cellsOf(CellScope.BASE).map { it.id }).isEqualTo(
			listOf(
				"thinkingcap-qwen-dispatcher/${ToolMode.INLINED_TOOL_CALLS.name}/$cervenyUjezd",
				"thinkingcap-qwen-dispatcher-b/${ToolMode.INLINED_TOOL_CALLS.name}/$cervenyUjezd"
			)
		)
	}
}
