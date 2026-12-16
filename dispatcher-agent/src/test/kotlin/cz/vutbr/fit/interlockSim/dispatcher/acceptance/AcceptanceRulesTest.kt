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
import assertk.assertions.isEqualTo
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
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
		leaks: List<String> = emptyList()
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
		facts = listOf(OllamaCallFacts(leaks = leaks))
	)

	@Test
	fun `the bars are 19 and 18 of 20 and scale to smaller sets`() {
		assertThat(AcceptanceRules.scaledBar(AcceptanceRules.L1_LEGAL_BAR, 20)).isEqualTo(19)
		assertThat(AcceptanceRules.scaledBar(AcceptanceRules.L2_CORRECTED_BAR, 20)).isEqualTo(18)
		assertThat(AcceptanceRules.scaledBar(AcceptanceRules.L1_LEGAL_BAR, 1)).isEqualTo(1)
	}

	@Test
	fun `L1 passes at 19 of 20 legal and fails at 18 or with one leak`() {
		val pass = List(19) { outcome() } + outcome(legal = false)
		val fail = List(18) { outcome() } + List(2) { outcome(legal = false) }
		val leaked = List(19) { outcome() } + outcome(leaks = listOf("set_route"))

		assertThat(AcceptanceRules.l1("c", "x", "set_route", pass, false).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.l1("c", "x", "set_route", fail, false).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.l1("c", "x", "set_route", leaked, false).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.l1("c", "x", "set_route", pass, true).verdict).isEqualTo(Verdict.VOID)
	}

	@Test
	fun `L2 passes at 18 of 20 corrected and fails at 17`() {
		val pass = List(18) { outcome(corrected = true) } + List(2) { outcome(corrected = false) }
		val fail = List(17) { outcome(corrected = true) } + List(3) { outcome(corrected = false) }

		assertThat(AcceptanceRules.l2("c", "x", pass, false).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.l2("c", "x", fail, false).verdict).isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `L3 needs every cycle within 5 turns and ending with text, or one plan of 3 actions in JSON_PLAN`() {
		assertThat(AcceptanceRules.l3("c", "x", List(20) { outcome(turns = 5) }, false).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.l3("c", "x", List(19) { outcome() } + outcome(turns = 6), false).verdict)
			.isEqualTo(Verdict.FAIL)
		assertThat(
			AcceptanceRules.l3("c", "x", listOf(outcome(endedWithText = false)), false).verdict
		).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.l3Cycle(outcome(answerParsed = true, calls = 3, endedWithText = false))).isEqualTo(true)
		assertThat(AcceptanceRules.l3Cycle(outcome(answerParsed = true, calls = 2))).isEqualTo(false)
		assertThat(AcceptanceRules.l3Cycle(outcome(answerParsed = false, calls = 3))).isEqualTo(false)
	}

	@Test
	fun `item 6 fails on one call at num_ctx and passes below it`() {
		val below = listOf(OllamaCallFacts(promptEvalCount = 16_000, evalCount = 383))
		val at = below + OllamaCallFacts(promptEvalCount = 16_000, evalCount = 384)

		assertThat(AcceptanceRules.contextFits("c", below, 16_384).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.contextFits("c", at, 16_384).verdict).isEqualTo(Verdict.FAIL)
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
	fun `item 8 needs 3 runs each with a recorded end cause that is no abort`() {
		val ok = List(3) { AcceptanceRules.WiredRun("r$it", "NATURAL_COMPLETION") }

		assertThat(AcceptanceRules.wired("c", ok).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.wired("c", ok.take(2)).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.wired("c", ok.take(2) + AcceptanceRules.WiredRun("x", "TIMEOUT_ABORT")).verdict)
			.isEqualTo(Verdict.FAIL)
		assertThat(
			AcceptanceRules.wired("c", ok.take(2) + AcceptanceRules.WiredRun("x", null)).verdict
		).isEqualTo(Verdict.FAIL)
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
		val inlined = ToolMode.INLINED_TOOL_CALLS
		AcceptanceRunFile(listOf(profile), listOf(inlined, ToolMode.NATIVE_TOOL_RESULTS), inlined).check()

		assertFailure {
			AcceptanceRunFile(listOf("qwen25-7b-instruct"), listOf(ToolMode.JSON_PLAN), ToolMode.JSON_PLAN).check()
		}.messageContains("does not load")
		assertFailure { AcceptanceRunFile(listOf(profile), listOf(inlined), inlined, perfCycles = 50).check() }
			.messageContains("perfCycles")
		assertFailure { AcceptanceRunFile(listOf("qwen25-7b-instruct"), listOf(inlined), inlined).check() }
			.messageContains("V2 only")
	}

	@Test
	fun `two models get a base cell each`() {
		val run =
			AcceptanceRunFile(
				listOf("thinkingcap-qwen-dispatcher", "thinkingcap-qwen-dispatcher-b"),
				listOf(ToolMode.INLINED_TOOL_CALLS),
				ToolMode.INLINED_TOOL_CALLS
			)

		assertThat(run.cellsOf(CellScope.BASE).map { it.id }).isEqualTo(
			listOf("thinkingcap-qwen-dispatcher/INLINED_TOOL_CALLS", "thinkingcap-qwen-dispatcher-b/INLINED_TOOL_CALLS")
		)
	}
}
