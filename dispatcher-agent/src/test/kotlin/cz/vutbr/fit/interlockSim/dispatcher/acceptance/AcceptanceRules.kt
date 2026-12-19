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

import kotlinx.serialization.Serializable
import kotlin.math.ceil

/** The verdict of one pass line (Issue #1631). */
enum class Verdict {
	PASS,
	FAIL,

	/** The set needed more than [AcceptanceRules.MAX_RERUNS] infrastructure reruns (R50). */
	VOID,

	/** The figure exists but the rule's minimum sample was not reached, or the profile gives the rule nothing to read. */
	NOT_MEASURED,

	/** The run plan does not run this item in this cell. */
	NOT_RUN
}

/** One pass line of the result file: the item, the grid cell, the corpus (where the item has one), the figure. */
@Serializable
data class PassLine(
	val item: String,
	val cell: String,
	val corpus: String? = null,
	val tool: String? = null,
	val verdict: Verdict,
	val figure: String,
	val rule: String
)

/** The recorded figures of item 7 for one cell (Issue #1631); `null` where nothing was measured. */
@Serializable
data class PerfFigures(
	val cycles: Int,
	val calls: Int,
	val cycleWallP50Ms: Double? = null,
	val cycleWallP95Ms: Double? = null,
	val cycleWallMaxMs: Double? = null,
	val prefillP50Ms: Double? = null,
	val decodeTokensPerSecond: Double? = null,
	val evalCountP50: Int? = null,
	val evalCountMax: Int? = null,
	val promptEvalCountP50: Int? = null,
	val promptEvalCountMax: Int? = null,
	val thinkingCharsP50: Int? = null,
	val contentCharsP50: Int? = null,
	val runaways: Int = 0,
	val maxPromptPlusEval: Int? = null
)

/**
 * Every pass rule of the acceptance test in one place (Issue #1631; bars of #1445). A trial set of `n` trials passes
 * at the #1445 bar scaled to `n` ([scaledBar]: 19/20 and 18/20 exactly at 20 trials), so the CI self-check can run
 * sets of one trial with the same rule.
 */
object AcceptanceRules {
	const val TRIALS_PER_TOOL: Int = 20
	const val L1_LEGAL_BAR: Int = 19
	const val L2_CORRECTED_BAR: Int = 18
	const val L3_MAX_TURNS: Int = 5
	const val L3_ACTIONS: Int = 3
	const val MIN_PERF_CYCLES: Int = 100
	const val MIN_RUNAWAY_CALLS: Int = 200
	const val WIRED_RUNS: Int = 3
	const val MAX_RERUNS: Int = 2

	/** The enforced GPU power limit below which a measurement is not taken (dispatcher-agent guide: at least 95 W). */
	const val MIN_ENFORCED_POWER_WATTS: Double = 95.0

	/** The #1445 bar of `k/20` for a set of [n] trials. */
	fun scaledBar(
		barOf20: Int,
		n: Int
	): Int = ceil(barOf20.toDouble() * n / TRIALS_PER_TOOL).toInt()

	/** Item 2 (L1) on one tool's set: at least the scaled 19/20 trials with a legal call, and no leaked call. */
	fun l1(
		cell: String,
		corpus: String,
		tool: String,
		set: List<TrialOutcome>,
		void: Boolean
	): PassLine {
		val n = set.size
		val legal = set.count { it.anyLegal }
		val leaks = set.sumOf { it.leaks }
		val verdict = verdictOf(void, n, legal >= scaledBar(L1_LEGAL_BAR, n) && leaks == 0)
		return PassLine(
			"L1",
			cell,
			corpus,
			tool,
			verdict,
			"$legal/$n legal calls, $leaks leaked",
			"at least ${scaledBar(L1_LEGAL_BAR, n)}/$n legal calls and 0 leaked"
		)
	}

	/** Item 3 (L2): at least the scaled 18/20 trials corrected after the injected typed denial. */
	fun l2(
		cell: String,
		corpus: String,
		set: List<TrialOutcome>,
		void: Boolean
	): PassLine {
		val n = set.size
		val corrected = set.count { it.correctedAfterDenial == true }
		return PassLine(
			"L2",
			cell,
			corpus,
			null,
			verdictOf(void, n, corrected >= scaledBar(L2_CORRECTED_BAR, n)),
			"$corrected/$n corrected",
			"at least ${scaledBar(L2_CORRECTED_BAR, n)}/$n corrected after the typed denial"
		)
	}

	/**
	 * One L3 cycle: in a tool-calling mode at most [L3_MAX_TURNS] turns ending with a text answer (an agent that hit
	 * `maxAgentIterations` never ends with text); in the JSON-plan mode one schema-valid answer with [L3_ACTIONS]
	 * actions.
	 */
	fun l3Cycle(o: TrialOutcome): Boolean =
		if (o.answerParsed != null) {
			o.answerParsed && o.modelCalls.size >= L3_ACTIONS && o.modelCalls.all { it.schemaValid }
		} else {
			o.turns <= L3_MAX_TURNS && o.endedWithText
		}

	/** Item 4 (L3): every cycle of the set passes [l3Cycle]. */
	fun l3(
		cell: String,
		corpus: String,
		set: List<TrialOutcome>,
		void: Boolean
	): PassLine {
		val n = set.size
		val good = set.count(::l3Cycle)
		return PassLine(
			"L3",
			cell,
			corpus,
			null,
			verdictOf(void, n, good == n),
			"$good/$n cycles; max ${set.maxOfOrNull { it.turns } ?: 0} turns",
			"every cycle: at most $L3_MAX_TURNS turns ending with text (JSON_PLAN: one schema-valid answer with " +
				"$L3_ACTIONS actions)"
		)
	}

	/** Item 6: every call's `prompt_eval_count + eval_count` stays below the profile's `num_ctx` (no context shift). */
	fun contextFits(
		cell: String,
		calls: List<OllamaCallFacts>,
		numCtx: Long
	): PassLine {
		val counted = calls.mapNotNull { it.promptPlusEval?.toLong() }
		val over = counted.count { it >= numCtx }
		val verdict =
			when {
				counted.isEmpty() -> Verdict.NOT_MEASURED
				over == 0 -> Verdict.PASS
				else -> Verdict.FAIL
			}
		return PassLine(
			"6",
			cell,
			verdict = verdict,
			figure = "$over of ${counted.size} calls at or over num_ctx $numCtx; max ${counted.maxOrNull() ?: "-"}",
			rule = "every call: prompt_eval_count + eval_count < num_ctx"
		)
	}

	/** The figures of item 7 over [cycles] (each the facts of one cycle's calls). */
	fun perfFigures(cycles: List<List<OllamaCallFacts>>): PerfFigures {
		val calls = cycles.flatten()
		val walls = cycles.map { c -> c.sumOf { it.wallMs } }.sorted()
		val evalMs = calls.mapNotNull { it.evalMs }.sum()
		val evalTokens = calls.filter { it.evalMs != null }.mapNotNull { it.evalCount }.sum()
		return PerfFigures(
			cycles = cycles.size,
			calls = calls.size,
			cycleWallP50Ms = percentile(walls, P50),
			cycleWallP95Ms = percentile(walls, P95),
			cycleWallMaxMs = walls.lastOrNull(),
			prefillP50Ms = percentile(calls.mapNotNull { it.promptEvalMs }.sorted(), P50),
			decodeTokensPerSecond = if (evalMs > 0) evalTokens / (evalMs / MILLIS_PER_SECOND) else null,
			evalCountP50 = percentile(calls.mapNotNull { it.evalCount?.toDouble() }.sorted(), P50)?.toInt(),
			evalCountMax = calls.mapNotNull { it.evalCount }.maxOrNull(),
			promptEvalCountP50 = percentile(calls.mapNotNull { it.promptEvalCount?.toDouble() }.sorted(), P50)?.toInt(),
			promptEvalCountMax = calls.mapNotNull { it.promptEvalCount }.maxOrNull(),
			thinkingCharsP50 = percentile(calls.map { it.thinkingChars.toDouble() }.sorted(), P50)?.toInt(),
			contentCharsP50 = percentile(calls.map { it.contentChars.toDouble() }.sorted(), P50)?.toInt(),
			runaways = calls.count { it.doneReason == DONE_REASON_LENGTH },
			maxPromptPlusEval = calls.mapNotNull { it.promptPlusEval }.maxOrNull()
		)
	}

	/**
	 * Item 7's pass rule: 0 runaways (`done_reason=length`) in at least [MIN_RUNAWAY_CALLS] calls with `num_predict` set,
	 * over at least [MIN_PERF_CYCLES] cycles. A profile without `num_predict` gives the rule nothing to read; a [run]
	 * that failed after model output is never a pass: a runaway in it fails, otherwise it is not measured.
	 */
	fun perf(
		cell: String,
		figures: PerfFigures,
		numPredict: Int?,
		run: PerfRun? = null
	): PassLine {
		val failure = run?.failure
		val verdict =
			when {
				figures.runaways > 0 -> Verdict.FAIL
				failure != null ||
					numPredict == null ||
					figures.cycles < MIN_PERF_CYCLES ||
					figures.calls < MIN_RUNAWAY_CALLS -> Verdict.NOT_MEASURED
				else -> Verdict.PASS
			}
		val failed = failure?.let { "run failed at cycle ${run.reachedCycles} of ${run.plannedCycles}: $it; " }.orEmpty()
		return PassLine(
			"7",
			cell,
			verdict = verdict,
			figure =
				failed +
					"${figures.runaways} runaways in ${figures.calls} calls over ${figures.cycles} cycles " +
					"(num_predict ${numPredict ?: "not set"}); cycle wall p50/p95/max ms " +
					"${figures.cycleWallP50Ms.fmt()}/${figures.cycleWallP95Ms.fmt()}/${figures.cycleWallMaxMs.fmt()}",
			rule =
				"0 runaways in at least $MIN_RUNAWAY_CALLS calls with num_predict, at least $MIN_PERF_CYCLES cycles"
		)
	}

	/** One wired run of item 8 as the result reads it from its run JSON. */
	@Serializable
	data class WiredRun(
		val runId: String,
		val endCause: String?,
		val contextShiftCalls: Long? = null
	)

	/** Item 8: at least [WIRED_RUNS] wired `cervenyUjezdAI` runs, each ending with a recorded cause that is no abort. */
	fun wired(
		cell: String,
		runs: List<WiredRun>
	): PassLine {
		val recorded = runs.count { it.endCause != null && it.endCause !in ABORT_CAUSES }
		return PassLine(
			"8",
			cell,
			verdict = if (runs.size >= WIRED_RUNS && recorded == runs.size) Verdict.PASS else Verdict.FAIL,
			figure = "$recorded/${runs.size} runs with a recorded end cause: ${runs.map { it.endCause ?: "none" }}",
			rule = "$WIRED_RUNS wired cervenyUjezdAI runs, each with a recorded end cause (no abort)"
		)
	}

	/** The end causes of a run the sweep killed or that crashed: no recorded end of the run itself. */
	val ABORT_CAUSES: Set<String> = setOf("TIMEOUT_ABORT", "CRASH")

	private fun verdictOf(
		void: Boolean,
		n: Int,
		passes: Boolean
	): Verdict =
		when {
			void -> Verdict.VOID
			n == 0 -> Verdict.NOT_RUN
			passes -> Verdict.PASS
			else -> Verdict.FAIL
		}

	/** The nearest-rank percentile [p] of [sorted], or `null` when it is empty. */
	fun percentile(
		sorted: List<Double>,
		p: Double
	): Double? = if (sorted.isEmpty()) null else sorted[(ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)]

	private fun Double?.fmt(): String = this?.let { "%.0f".format(it) } ?: "-"

	const val DONE_REASON_LENGTH: String = "length"
	private const val P50 = 0.50
	private const val P95 = 0.95
	private const val MILLIS_PER_SECOND = 1000.0
}
