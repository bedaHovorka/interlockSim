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
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialNetwork
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialRun
import kotlinx.serialization.json.Json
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
		calls = listOf(JudgedCall("set_route", emptyMap(), legal, schemaValid = true)),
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
		assertThat(line.figure).contains(", 0 leaked, 2 written in thinking")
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

	private val accepted = "Tool set_route returned: accepted; its outcome comes in the next cycle message."
	private val refused = "Tool set_route returned an error: REFUSED (CONFLICT, WAIT) — the route is held"

	private fun action(
		result: String? = accepted,
		legal: Boolean = true,
		schemaValid: Boolean = true
	) = JudgedCall("set_route", emptyMap(), legal, schemaValid, result = result)

	private val noOp =
		JudgedCall("no_op", emptyMap(), legal = true, schemaValid = true, result = "Tool no_op returned: ok")

	private fun cycle(
		vararg calls: JudgedCall,
		turns: Int = 3,
		endedWithText: Boolean = true,
		answerParsed: Boolean? = null,
		asks: Boolean? = true
	) = outcome(turns = turns, endedWithText = endedWithText, answerParsed = answerParsed)
		.copy(calls = calls.toList(), asksForAction = asks)

	private fun l3(
		set: List<TrialOutcome>,
		l1Trials: List<TrialOutcome> = emptyList()
	) = AcceptanceRules.l3("c", "x", set, false, set.size, l1Trials)

	@Test
	fun `an L3 cycle has valid calls with a legal one, at most 3 accepted actions, 5 turns and a text end`() {
		val passes = AcceptanceRules::l3Cycle

		assertThat(passes(cycle(action())), name = "one action").isTrue()
		assertThat(passes(cycle(action(), action(), action(), noOp, turns = 5)), name = "3 actions and a no_op").isTrue()
		assertThat(passes(cycle(action(refused, legal = false), action())), name = "a refused call, corrected").isTrue()
		assertThat(passes(cycle()), name = "Done with no call").isFalse()
		assertThat(passes(cycle(action(), action(), action(), action())), name = "4 accepted actions").isFalse()
		assertThat(passes(cycle(action(), action(schemaValid = false))), name = "a schema-invalid call").isFalse()
		assertThat(passes(cycle(action(legal = false))), name = "no legal call").isFalse()
		assertThat(passes(cycle(action(), turns = 6)), name = "6 turns").isFalse()
		assertThat(passes(cycle(action(), endedWithText = false)), name = "no text end").isFalse()
	}

	@Test
	fun `an L3 cycle needs an accepted action only when its message asks for one`() {
		val passes = AcceptanceRules::l3Cycle

		assertThat(passes(cycle(noOp, asks = false)), name = "no_op, nothing asked").isTrue()
		assertThat(passes(cycle(noOp, asks = true)), name = "no_op, an action asked").isFalse()
		assertThat(passes(cycle(noOp, asks = null)), name = "no_op, an old ledger line").isFalse()
		assertThat(passes(cycle(action(refused), asks = true)), name = "only a refused action").isFalse()
		assertThat(passes(cycle(action(null), asks = true)), name = "an action that got no result").isFalse()
		val cut = "Tool set_route returned an error: The reply that carried this call was cut"
		assertThat(passes(cycle(action(cut), asks = true)), name = "an action the tool did not apply").isFalse()
	}

	@Test
	fun `a JSON_PLAN cycle needs a parsed answer, not turns and a text end, and its legal calls count as accepted`() {
		val plan = { calls: Int, parsed: Boolean ->
			cycle(*Array(calls) { action(result = null) }, turns = 9, endedWithText = false, answerParsed = parsed)
		}

		assertThat(AcceptanceRules.l3Cycle(plan(1, true))).isTrue()
		assertThat(AcceptanceRules.l3Cycle(plan(3, true))).isTrue()
		assertThat(AcceptanceRules.l3Cycle(plan(4, true)), name = "4 actions").isFalse()
		assertThat(AcceptanceRules.l3Cycle(plan(1, false)), name = "not parsed").isFalse()
		assertThat(AcceptanceRules.l3Cycle(cycle(noOp, answerParsed = true)), name = "no_op, an action asked").isFalse()
	}

	@Test
	fun `L3 needs every cycle and one multi-call cycle among the cell's L1 and L3 trials`() {
		val single = cycle(action(), noOp)
		val multi = cycle(action(), action())

		assertThat(l3(List(19) { single } + multi).verdict, name = "multi-call in L3").isEqualTo(Verdict.PASS)
		assertThat(l3(List(20) { single }, listOf(single, multi)).verdict, name = "in L1").isEqualTo(Verdict.PASS)
		assertThat(l3(List(20) { single }, listOf(single)).verdict, name = "none").isEqualTo(Verdict.NOT_MEASURED)
		assertThat(
			l3(List(20) { single }, listOf(cycle(action(), action(legal = false)))).verdict,
			name = "one of the two is not legal"
		).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(l3(List(19) { multi } + cycle(noOp)).verdict, name = "a failed cycle").isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `the L3 figure reports the cycles by accepted actions, the refused calls, the turns and the multi-call cycles`() {
		val set =
			listOf(
				cycle(noOp, asks = false, turns = 2),
				cycle(action(refused, legal = false), action(), turns = 4),
				cycle(action(), action())
			)

		val line = l3(set, listOf(cycle(action(), action(), action())))

		assertThat(line.figure).isEqualTo(
			"3/3 cycles; cycles by accepted actions 0: 1, 1: 1, 2: 1; 1 refused calls; 0 lost calls; max 4 turns; " +
				"2 multi-call cycles in L1 and L3"
		)
		assertThat(line.rule).contains("at most 3 accepted actions")
	}

	/** An L2 trial: the injected refused call, then [next], judged as [TrialJudge.correctedAfterDenial] judges it. */
	private fun afterDenial(
		next: JudgedCall?,
		corrected: Boolean,
		asks: Boolean?
	) = outcome(corrected = corrected)
		.copy(calls = listOfNotNull(action(refused, legal = false), next), injected = true, asksForAction = asks)

	@Test
	fun `a no_op after the injected denial corrects it only when the message asks for no action`() {
		val answer = { next: JudgedCall?, asks: Boolean? -> afterDenial(next, false, asks).denialAnswer }

		assertThat(answer(noOp, false), name = "does not ask").isEqualTo(DenialAnswer.NO_OP)
		assertThat(answer(noOp, true), name = "asks").isEqualTo(DenialAnswer.MISSED_NO_OP)
		assertThat(answer(noOp, null), name = "unknown").isEqualTo(DenialAnswer.MISSED_NO_OP)
		assertThat(answer(noOp.copy(legal = false, lost = true, result = null), false), name = "lost no_op")
			.isEqualTo(DenialAnswer.LOST_CALL)
		assertThat(answer(noOp.copy(legal = false, schemaValid = false), false), name = "invalid no_op")
			.isEqualTo(DenialAnswer.WRONG_CALL)
		assertThat(answer(action(refused, legal = false), false), name = "the refused call again")
			.isEqualTo(DenialAnswer.WRONG_CALL)
		assertThat(answer(null, false), name = "no further call").isEqualTo(DenialAnswer.NO_CALL)
		assertThat(afterDenial(noOp, true, true).denialAnswer, name = "no_op after WAIT").isEqualTo(DenialAnswer.NO_OP)
		assertThat(afterDenial(action(), true, null).denialAnswer, name = "an action").isEqualTo(DenialAnswer.ACTION)
	}

	@Test
	fun `L2 counts the corrected no_op and splits its figure by answer and by asking message`() {
		val lost = action(null, legal = false).copy(lost = true)
		val set =
			List(15) { afterDenial(action(), true, true) } + List(3) { afterDenial(noOp, false, false) } +
				afterDenial(noOp, false, true) + afterDenial(lost, false, false)

		val line = AcceptanceRules.l2("c", "x", set, false, 20)

		assertThat(line.verdict, name = line.figure).isEqualTo(Verdict.PASS)
		assertThat(line.figure).isEqualTo(
			"18/20 corrected (15 by an action, 3 by no_op); missed: 1 by no_op, 0 by a wrong call, 1 by a lost call, " +
				"0 without a further call; 1 lost calls; messages that ask for an action: 15/16 corrected, others: 3/4"
		)
		val bar = AcceptanceRules.l2("c", "x", set.drop(1) + afterDenial(noOp, false, null), false, 20)
		assertThat(bar.verdict, name = "17 of 20").isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `L1 reports its lost calls`() {
		val lost = action(null, legal = false).copy(lost = true)

		val line = AcceptanceRules.l1("c", "x", "set_route", List(20) { cycle(action(), lost) }, false, 20)

		assertThat(line.figure).isEqualTo("20/20 legal calls, 0 leaked, 20 lost calls")
	}

	@Test
	fun `a ledger line written before the asked-action field loads`() {
		val json = Json { encodeDefaults = false }
		val old = json.encodeToString(TrialOutcome.serializer(), outcome())

		assertThat(old).doesNotContain("asksForAction")
		assertThat(old).doesNotContain("lost")
		assertThat(json.decodeFromString(TrialOutcome.serializer(), old).asksForAction).isNull()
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
		assertThat(AcceptanceRules.contextFits("c", unmeasured, 16_384).figure).contains(", 1 without both counters")
		assertThat(AcceptanceRules.contextFits("c", emptyList(), 16_384).verdict).isEqualTo(Verdict.NOT_MEASURED)
	}

	@Test
	fun `item 6 is not measured when the items 6-7 run failed, unless a call reached num_ctx`() {
		val below = listOf(OllamaCallFacts(promptEvalCount = 16_000, evalCount = 383))
		val at = below + OllamaCallFacts(promptEvalCount = 16_000, evalCount = 384)
		val ended = PerfRun(plannedCycles = 150, reachedCycles = 150, cycles = emptyList())
		val failed = ended.copy(reachedCycles = 8, failure = "ENGINE_STALLED")

		assertThat(AcceptanceRules.contextFits("c", below, 16_384, ended).verdict).isEqualTo(Verdict.PASS)
		val line = AcceptanceRules.contextFits("c", below, 16_384, failed)
		assertThat(line.verdict).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(line.figure).contains("run failed at cycle 8 of 150: ENGINE_STALLED")
		assertThat(AcceptanceRules.contextFits("c", at, 16_384, failed).verdict).isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `item 6 is not measured when the run file selected the items 6-7 run but none was kept`() {
		val below = listOf(OllamaCallFacts(promptEvalCount = 16_000, evalCount = 383))
		val at = below + OllamaCallFacts(promptEvalCount = 16_000, evalCount = 384)

		val line = AcceptanceRules.contextFits("c", below, 16_384, null, runSelected = true)
		assertThat(line.verdict).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(line.figure).contains("the items 6-7 run was never kept")
		assertThat(AcceptanceRules.contextFits("c", at, 16_384, null, runSelected = true).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.contextFits("c", below, 16_384).verdict).isEqualTo(Verdict.PASS)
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
		val ok = List(3) { wiredRun("r$it") }

		assertThat(AcceptanceRules.wired("c", ok).verdict).isEqualTo(Verdict.PASS)
		assertThat(AcceptanceRules.wired("c", ok.take(2)).verdict).isEqualTo(Verdict.FAIL)
		// The ruled bar is exactly 3 wired runs: a larger grid is a run-file error, never more evidence.
		assertThat(
			AcceptanceRules.wired("c", ok + wiredRun("r3")).verdict
		).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.wired("c", ok + ok + ok).verdict).isEqualTo(Verdict.FAIL)
		assertThat(AcceptanceRules.wired("c", ok.take(2) + wiredRun("x", "TIMEOUT_ABORT")).verdict)
			.isEqualTo(Verdict.FAIL)
		assertThat(
			AcceptanceRules.wired("c", ok.take(2) + wiredRun("x", null)).verdict
		).isEqualTo(Verdict.FAIL)
		listOf("DISPATCHER_IDLE", "TERMINATED_EARLY", "STARVED", "MANUAL_STOP").forEach { early ->
			val line = AcceptanceRules.wired("c", ok.take(2) + wiredRun("x", early))
			assertThat(line.verdict, name = early).isEqualTo(Verdict.FAIL)
			assertThat(line.figure, name = early).contains("2/3 runs ended NATURAL_COMPLETION")
		}
	}

	private fun wiredRun(
		id: String,
		endCause: String? = "NATURAL_COMPLETION"
	) = AcceptanceRules.WiredRun(
		id,
		endCause,
		longestSkippedOfferStreakSimSeconds = 0.0,
		holdTrainAccepted = false,
		circuitBreakerState = "CLOSED"
	)

	/** Item 8 over two clean runs and [third]. */
	private fun withThird(third: AcceptanceRules.WiredRun) =
		AcceptanceRules.wired("c", listOf(wiredRun("r0"), wiredRun("r1"), third))

	@Test
	fun `item 8 passes a skipped offer streak of 60 s and fails at 61 s`() {
		assertThat(withThird(wiredRun("x").copy(longestSkippedOfferStreakSimSeconds = 60.0)).verdict)
			.isEqualTo(Verdict.PASS)
		assertThat(withThird(wiredRun("x").copy(longestSkippedOfferStreakSimSeconds = 61.0)).verdict)
			.isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `item 8 asks for a railway review of a long streak in a run with an accepted HoldTrain`() {
		val held = wiredRun("x").copy(longestSkippedOfferStreakSimSeconds = 61.0, holdTrainAccepted = true)

		assertThat(withThird(held).verdict).isEqualTo(Verdict.RAILWAY_REVIEW)
		// A hold excuses no other failure.
		assertThat(withThird(held.copy(circuitBreakerState = "OPEN")).verdict).isEqualTo(Verdict.FAIL)
		assertThat(withThird(held.copy(endCause = "STARVED")).verdict).isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `item 8 fails on a breaker that is open at the end`() {
		assertThat(withThird(wiredRun("x").copy(circuitBreakerState = "OPEN")).verdict).isEqualTo(Verdict.FAIL)
		assertThat(withThird(wiredRun("x").copy(circuitBreakerState = "HALF_OPEN")).verdict).isEqualTo(Verdict.PASS)
	}

	@Test
	fun `item 8 is not measured on a missing value, and never passes`() {
		listOf(
			wiredRun("x").copy(longestSkippedOfferStreakSimSeconds = null),
			wiredRun("x").copy(circuitBreakerState = null),
			wiredRun("x").copy(longestSkippedOfferStreakSimSeconds = 61.0, holdTrainAccepted = null)
		).forEach {
			assertThat(withThird(it).verdict, name = "$it").isEqualTo(Verdict.NOT_MEASURED)
		}
	}

	@Test
	fun `item 8 prefers FAIL over NOT_MEASURED`() {
		val mixed =
			listOf(
				wiredRun("r0"),
				wiredRun("r1").copy(longestSkippedOfferStreakSimSeconds = null),
				wiredRun("x", "TIMEOUT_ABORT")
			)

		assertThat(AcceptanceRules.wired("c", mixed).verdict).isEqualTo(Verdict.FAIL)
	}

	@Test
	fun `item 8 reports the quiet times and does not judge them`() {
		val quiet = wiredRun("x").copy(quietSeconds = 500.0, queuedTrainCouldEnter = true, queuedQuietSeconds = 300.0)

		val line = withThird(quiet)

		assertThat(line.verdict).isEqualTo(Verdict.PASS)
		assertThat(line.figure).contains("500")
		assertThat(line.figure).contains("300")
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
