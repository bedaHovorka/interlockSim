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

import cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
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

	/** Not an automatic fail and not a pass: a railway reviewer reads the run (item 8, ruling of 2027-01-01). */
	RAILWAY_REVIEW,

	/** The run plan does not run this item in this cell. */
	NOT_RUN,

	/** The station's corpus has fewer target states of the tool than the trials ask for (Issue #1737). */
	NOT_APPLICABLE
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
 * Every pass rule of the acceptance test in one place (Issue #1631; bars of #1445). A trial set of `n` planned trials
 * passes at the #1445 bar scaled to `n` ([scaledBar]: 19/20 and 18/20 exactly at 20 trials), so the CI self-check can
 * run sets of one trial with the same rule; a set with fewer finished trials than planned is not measured.
 */
object AcceptanceRules {
	const val TRIALS_PER_TOOL: Int = 20
	const val L1_LEGAL_BAR: Int = 19
	const val L2_CORRECTED_BAR: Int = 18
	const val L3_MAX_TURNS: Int = 5

	/** The most accepted actions of an L3 cycle, and the legal actions a corpus cycle offers to be an L3 cycle. */
	const val L3_ACTIONS: Int = 3

	/** The legal calls other than `no_op` that make a cycle a multi-call cycle (Issue #1828). */
	const val MULTI_CALL_ACTIONS: Int = 2
	const val MIN_PERF_CYCLES: Int = 100
	const val MIN_RUNAWAY_CALLS: Int = 200
	const val WIRED_RUNS: Int = 3
	const val MAX_RERUNS: Int = 2

	/** Item 8: the longest a wired run may leave a NEXT SECTION offer skipped, in simulated seconds. */
	const val MAX_SKIPPED_OFFER_STREAK_SECONDS: Double = 60.0

	/** The enforced GPU power limit below which a measurement is not taken (skill `dispatcher-run`: at least 95 W). */
	const val MIN_ENFORCED_POWER_WATTS: Double = 95.0

	/** The #1445 bar of `k/20` for a set of [n] trials. */
	fun scaledBar(
		barOf20: Int,
		n: Int
	): Int = ceil(barOf20.toDouble() * n / TRIALS_PER_TOOL).toInt()

	/**
	 * Item 2 (L1) on one tool's set of [planned] trials: at least the scaled 19/20 of [planned] with a legal call, and no
	 * leaked call. A call Koog never ran is not legal ([TrialOutcome.lostCalls], Issue #1828). A set with fewer
	 * finished trials than [planned] (not void) is not measured. A tool with fewer than [planned] target states on the
	 * station ([available]; arbiter ruling of 2026-12-20, Issue #1737) is "not applicable" there: listed in the result,
	 * never dropped silently.
	 */
	fun l1(
		cell: String,
		corpus: String,
		tool: String,
		set: List<TrialOutcome>,
		void: Boolean,
		planned: Int,
		available: Int = planned
	): PassLine {
		if (available < planned) {
			return PassLine(
				"L1",
				cell,
				corpus,
				tool,
				Verdict.NOT_APPLICABLE,
				"$available target states of $tool on $corpus, fewer than $planned",
				"a tool with fewer than $planned target states on the station is not applicable there"
			)
		}
		val n = set.size
		val legal = set.count { it.anyLegal }
		val leaks = set.sumOf { it.leaks }
		val bar = scaledBar(L1_LEGAL_BAR, planned)
		val written = set.sumOf { it.thinkingCalls }
		val inThinking = if (written > 0) ", $written written in thinking" else ""
		return PassLine(
			"L1",
			cell,
			corpus,
			tool,
			verdictOf(void, n, planned, legal >= bar && leaks == 0),
			finished(n, planned) + "$legal/$n legal calls, $leaks leaked$inThinking, ${set.sumOf { it.lostCalls }} lost calls",
			"at least $bar/$planned legal calls and 0 leaked"
		)
	}

	/**
	 * Item 3 (L2) on a set of [planned] trials: at least the scaled 18/20 corrected after the injected typed denial
	 * ([TrialOutcome.denialAnswer]). A legal `no_op` straight after the denial counts as corrected when the cycle message
	 * asks for no action (Issue #1828: agent-architect and traffic-simulation-expert, accepted by the owner on
	 * 2026-12-24, after the probe of #1809 step 6 was seen and before any acceptance trial; it loosens the old rule). The
	 * figure splits the trials by their answer, and by whether the message asks for an action.
	 */
	fun l2(
		cell: String,
		corpus: String,
		set: List<TrialOutcome>,
		void: Boolean,
		planned: Int
	): PassLine {
		val n = set.size
		val answers = set.groupingBy { it.denialAnswer }.eachCount()
		val count = { answer: DenialAnswer -> answers[answer] ?: 0 }
		val corrected = set.count { it.denialAnswer.corrected }
		val (others, asking) = set.partition { it.asksForAction == false }
		val ofCorrected = { trials: List<TrialOutcome> -> "${trials.count { it.denialAnswer.corrected }}/${trials.size}" }
		val bar = scaledBar(L2_CORRECTED_BAR, planned)
		return PassLine(
			"L2",
			cell,
			corpus,
			null,
			verdictOf(void, n, planned, corrected >= bar),
			finished(n, planned) + "$corrected/$n corrected (${count(DenialAnswer.ACTION)} by an action, " +
				"${count(DenialAnswer.NO_OP)} by no_op); missed: ${count(DenialAnswer.MISSED_NO_OP)} by no_op, " +
				"${count(DenialAnswer.WRONG_CALL)} by a wrong call, ${count(DenialAnswer.LOST_CALL)} by a lost call, " +
				"${count(DenialAnswer.NO_CALL)} without a further call; ${set.sumOf { it.lostCalls }} lost calls; " +
				"messages that ask for an action: ${ofCorrected(asking)} corrected, others: ${ofCorrected(others)}",
			"at least $bar/$planned corrected after the typed denial; a legal no_op corrects it only when the cycle " +
				"message asks for no action"
		)
	}

	/**
	 * One L3 cycle (Issue #1828: the joined rule of the agent-architect and the traffic-simulation-expert, 2026-12-24,
	 * made after the probe of #1809 step 6 was seen and before any acceptance trial; it replaces "exactly 3 calls"):
	 * - at least one model call, every one schema-valid, and at least one legal ([TrialOutcome.anyLegal]; a legal
	 *   `no_op` counts);
	 * - at most [L3_ACTIONS] accepted actions ([TrialOutcome.acceptedActions]), and at least one when the cycle message
	 *   asks for one ([TrialOutcome.asksForAction]; not known counts as asked);
	 * - in a tool-calling mode at most [L3_MAX_TURNS] turns and a real text end ([TrialOutcome.endedWithText]: the last
	 *   reply parses, calls no tool, has non-blank content and `done_reason == "stop"`; an agent that hit
	 *   `maxAgentIterations` never ends so); in the JSON-plan mode one answer the production parser accepts instead.
	 */
	fun l3Cycle(o: TrialOutcome): Boolean {
		val calls = o.anyLegal && o.modelCalls.all { it.schemaValid }
		val leastActions = if (o.asksForAction == false) 0 else 1
		val closed = o.answerParsed ?: (o.turns <= L3_MAX_TURNS && o.endedWithText)
		return calls && o.acceptedActions in leastActions..L3_ACTIONS && closed
	}

	/**
	 * Item 4 (L3): every one of the [planned] cycles of the set passes [l3Cycle]. A cell whose cycles all pass must also
	 * show at least one cycle with [MULTI_CALL_ACTIONS] or more legal calls other than `no_op` among its finished L3 and
	 * L1 trials ([l1Trials]), else the item is not measured: 20 cycles of `no_op` and text prove no multi-call. The
	 * cycles by number of accepted actions, the refused calls and the maximum turns are reported with no bar.
	 */
	fun l3(
		cell: String,
		corpus: String,
		set: List<TrialOutcome>,
		void: Boolean,
		planned: Int,
		l1Trials: List<TrialOutcome> = emptyList()
	): PassLine {
		val n = set.size
		val good = set.count(::l3Cycle)
		val multiCall = (set + l1Trials).count { it.legalActions >= MULTI_CALL_ACTIONS }
		val cycles = verdictOf(void, n, planned, good == planned)
		val byActions = set.groupingBy { it.acceptedActions }.eachCount().toSortedMap()
		val distribution = byActions.entries.joinToString { (actions, count) -> "$actions: $count" }.ifEmpty { "-" }
		return PassLine(
			"L3",
			cell,
			corpus,
			null,
			if (cycles == Verdict.PASS && multiCall == 0) Verdict.NOT_MEASURED else cycles,
			finished(n, planned) + "$good/$n cycles; cycles by accepted actions $distribution; " +
				"${set.sumOf {
					it.refusedCalls
				}} refused calls; ${set.sumOf { it.lostCalls }} lost calls; max ${set.maxOfOrNull { it.turns } ?: 0} turns; " +
				"$multiCall multi-call cycles in L1 and L3",
			"every cycle of $planned: schema-valid calls with at least 1 legal, at most $L3_ACTIONS accepted actions " +
				"(at least 1 when the message asks for one), at most $L3_MAX_TURNS turns, then a text end (JSON_PLAN: one " +
				"parsed answer instead of turns and text end); and at least 1 L1 or L3 cycle of the cell with " +
				"$MULTI_CALL_ACTIONS or more legal calls other than no_op, else not measured"
		)
	}

	/**
	 * Item 6: every call's `prompt_eval_count + eval_count` stays below the profile's `num_ctx` (no context shift). A
	 * call at or over it fails the line; otherwise a call without both counters, no call at all, a failed items 6-7
	 * [run] (its calls are only the first cycles, Issue #1828), or a [runSelected] run of this cell that this assembly
	 * found none kept of leaves it not measured (the deep cycles of the items 6-7 run are the only evidence for the
	 * late ones, where the context is largest; the L1-L3 calls alone prove nothing about them).
	 */
	fun contextFits(
		cell: String,
		calls: List<OllamaCallFacts>,
		numCtx: Long,
		run: PerfRun? = null,
		runSelected: Boolean = false
	): PassLine {
		val counted = calls.mapNotNull { it.promptPlusEval?.toLong() }
		val unmeasured = calls.size - counted.size
		val over = counted.count { it >= numCtx }
		val noRunKept = runSelected && run == null
		val verdict =
			when {
				over > 0 -> Verdict.FAIL
				unmeasured > 0 || calls.isEmpty() || run?.failure != null || noRunKept -> Verdict.NOT_MEASURED
				else -> Verdict.PASS
			}
		return PassLine(
			"6",
			cell,
			verdict = verdict,
			figure =
				failureOf(run) +
					(if (noRunKept) "the items 6-7 run was never kept; " else "") +
					"$over of ${calls.size} calls at or over num_ctx $numCtx, $unmeasured without both counters; " +
					"max ${counted.maxOrNull() ?: "-"}",
			rule =
				"every call: prompt_eval_count + eval_count < num_ctx, and the selected items 6-7 run was kept " +
					"and did not fail"
		)
	}

	/** The figure's lead of a failed items 6-7 [run]. */
	private fun failureOf(run: PerfRun?): String =
		run?.failure?.let { "run failed at cycle ${run.reachedCycles} of ${run.plannedCycles}: $it; " }.orEmpty()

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
		val verdict =
			when {
				figures.runaways > 0 -> Verdict.FAIL

				run?.failure != null ||
					numPredict == null ||
					figures.cycles < MIN_PERF_CYCLES ||
					figures.calls < MIN_RUNAWAY_CALLS -> Verdict.NOT_MEASURED

				else -> Verdict.PASS
			}
		return PassLine(
			"7",
			cell,
			verdict = verdict,
			figure =
				failureOf(run) +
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
		val contextShiftCalls: Long? = null,
		val longestSkippedOfferStreakSimSeconds: Double? = null,
		/** Whether the command stream has an accepted `HoldTrain`; `null` without a command stream. */
		val holdTrainAccepted: Boolean? = null,
		val circuitBreakerState: String? = null,
		/** Report only: simulated seconds from the last accepted command to the end time. */
		val quietSeconds: Double? = null,
		/** Report only: a train is queued at the end while present trains are below the capacity shown. */
		val queuedTrainCouldEnter: Boolean? = null,
		/** Report only, when [queuedTrainCouldEnter]: seconds from the last accepted command or EXIT to the end. */
		val queuedQuietSeconds: Double? = null
	)

	/**
	 * Item 8 by station (arbiter ruling of 2026-12-20, Issue #1737): [WIRED_RUNS] wired runs of the cell's station, and
	 * each ends `NATURAL_COMPLETION` at its end time. A run that ends on the #943 stall bound, on the idle-work stop
	 * (`DISPATCHER_IDLE`), on an abort or on any other early end fails the cell (R7: a watchdog stop is a failed run).
	 *
	 * A natural end alone does not show that the dispatcher worked to the end (ruling of the railway-civil-engineer,
	 * 2027-01-01, Issue #1976). So a run also fails when its longest skipped offer streak is over
	 * [MAX_SKIPPED_OFFER_STREAK_SECONDS] or its circuit breaker is open at the end; a long streak in a run with an
	 * accepted `HoldTrain` is a [Verdict.RAILWAY_REVIEW] instead. A run without a judged figure is not measured.
	 * The quiet times are reported and never judged; the quality of the dispatching is recorded, not judged.
	 */
	fun wired(
		cell: String,
		runs: List<WiredRun>
	): PassLine {
		val natural = runs.count { it.endCause == NATURAL_COMPLETION }
		val longStreak = runs.filter { (it.longestSkippedOfferStreakSimSeconds ?: 0.0) > MAX_SKIPPED_OFFER_STREAK_SECONDS }
		val failed =
			runs.size != WIRED_RUNS ||
				natural != runs.size ||
				runs.any { it.circuitBreakerState == BREAKER_OPEN } ||
				longStreak.any { it.holdTrainAccepted == false }
		val unmeasured =
			runs.any { it.longestSkippedOfferStreakSimSeconds == null || it.circuitBreakerState == null } ||
				longStreak.any { it.holdTrainAccepted == null }
		val verdict =
			when {
				failed -> Verdict.FAIL
				unmeasured -> Verdict.NOT_MEASURED
				longStreak.isNotEmpty() -> Verdict.RAILWAY_REVIEW
				else -> Verdict.PASS
			}
		return PassLine(
			"8",
			cell,
			verdict = verdict,
			figure =
				"$natural/${runs.size} runs ended $NATURAL_COMPLETION: ${runs.map { it.endCause ?: "none" }}; " +
					"longest skipped offer streak s ${runs.map { it.longestSkippedOfferStreakSimSeconds.fmt() }}, " +
					"accepted HoldTrain ${runs.map { it.holdTrainAccepted ?: "-" }}; " +
					"breaker at end ${runs.map { it.circuitBreakerState ?: "-" }}; " +
					"not judged: quiet s at end ${runs.map { it.quietSeconds.fmt() }}, " +
					"queued train could enter ${runs.map { it.queuedTrainCouldEnter ?: "-" }}, " +
					"s since the last command or exit then ${runs.map { it.queuedQuietSeconds.fmt() }}",
			rule =
				"$WIRED_RUNS wired runs of the cell's station, each ending $NATURAL_COMPLETION at its end time, with no " +
					"skipped offer streak over ${MAX_SKIPPED_OFFER_STREAK_SECONDS.fmt()} s (with an accepted HoldTrain: " +
					"railway review) and the circuit breaker not $BREAKER_OPEN at the end"
		)
	}

	private val NATURAL_COMPLETION: String = RunEndCause.NATURAL_COMPLETION.name
	private val BREAKER_OPEN: String = LlmCircuitBreaker.State.OPEN.name

	private fun verdictOf(
		void: Boolean,
		n: Int,
		planned: Int,
		passes: Boolean
	): Verdict =
		when {
			void -> Verdict.VOID
			planned == 0 -> Verdict.NOT_RUN
			n < planned -> Verdict.NOT_MEASURED
			passes -> Verdict.PASS
			else -> Verdict.FAIL
		}

	/** The figure's lead of a set with fewer finished trials than planned. */
	private fun finished(
		n: Int,
		planned: Int
	): String = if (n < planned) "$n/$planned finished; " else ""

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
