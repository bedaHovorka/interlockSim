/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import kotlin.math.ceil

/**
 * The parts of what one `/api/chat` call sends the model (Issue #1637, SP11.6). The static parts are the system
 * prompt and the tool schemas, fixed for a run; the dynamic parts make up the cycle message.
 *
 * @property isStatic `true` for a part fixed at wiring.
 */
enum class PromptPart(
	val isStatic: Boolean
) {
	/** The DISPATCHER procedure and rules (`KoogAgentFactory.buildSystemPrompt`). */
	PROCEDURE(true),

	/**
	 * The STATION TOPOLOGY block without its route lines ([ROUTES]) and without the worked examples. The closing
	 * "… more routes not shown" line of a cut route block counts here.
	 */
	STATION_TOPOLOGY(true),

	/**
	 * The route lines of the V1 STATION TOPOLOGY (Issue #1633): the lines `StationTopologySerializer.routeSection`
	 * shows within this budget, by its own ordering. V2 renders no route block. A static part, but not a counted cut
	 * part: its cut is the serializer's own closing line, fixed per station and run.
	 */
	ROUTES(true),

	/** The worked examples at the end of the V1 STATION TOPOLOGY block (`StationTopologySerializer.workedExamplesText`). */
	WORKED_EXAMPLES(true),

	/** The tool schemas: name, description and parameters of every tool of the surface (`ToolSchemaText`). */
	TOOL_SCHEMAS(true),

	/** The block of the last cycles (`CycleHistory`, bounded by `historyN`); cut by [PromptBudget.fitNewestLines]. */
	CYCLE_HISTORY(false),

	/** The outcome lines of the actions since the last cycle; cut by [PromptBudget.fitLines]. */
	OUTCOME_LINES(false),

	/** The note of the trains left without a command (`SkippedTrainsNote`, bounded at five train lines). */
	SKIPPED_TRAINS(false),

	/** The active trains with their NEXT SECTION clause and the queued trains; cut by [PromptBudget.fitLines]. */
	TRAINS(false),

	/**
	 * The YOUR ROUTES block of V2 (`YourRoutesBlock`, #1249) with its header; cut by [PromptBudget.fitLines], which
	 * measures the header with the kept lines. The header counts here, not in [CYCLE_FRAME]: at about 75 tokens it
	 * is too big for V2's 250-token frame budget.
	 */
	YOUR_ROUTES(false),

	/**
	 * The fixed lines of the cycle message: the dispatch-cycle time line, the active count line, the queued-count
	 * line, the name rule with its switch-and-signal sentence, the approve reminder (when a train is queued), the
	 * closing line (with the line after it on `PromptVariant.V2_REAL_CALLS`), the header of the outcome block and the
	 * header and closing line of the history block. The
	 * YOUR ROUTES header is not one of them: it counts in [YOUR_ROUTES].
	 */
	CYCLE_FRAME(false);

	companion object {
		/** The dynamic parts that have a cut rule; the run JSON counts their cuts. */
		val CUT_PARTS: List<PromptPart> = listOf(CYCLE_HISTORY, OUTCOME_LINES, TRAINS, YOUR_ROUTES)
	}
}

/**
 * The token budget per prompt part (Issue #1637, SP11.6), in one place for both tool surfaces.
 *
 * The budgets are model tokens. A text is measured by [tokensOf]: [PromptTokenEstimate.of] times the model profile's
 * calibration factor ([tokenFactor], `promptTokenFactor`), rounded up. The rule every profile keeps
 * ([fits], checked when the profile file loads): the sum of the budgets of its surface plus the expected output
 * (`num_predict` of the profile) stays below `num_ctx`. A profile without a `num_predict` cap reserves no output.
 *
 * A part over its budget (agent-architect, decided in #1637):
 * - a static part fails at wiring ([requireStaticPartsFit]);
 * - a dynamic list part ([PromptPart.CUT_PARTS]) is cut from its end by [fitLines], which ends the kept lines with
 *   one line saying what was left out, so the model never reads a cut list as complete; the history block, whose
 *   newest entries matter most, is cut from its oldest end by [fitNewestLines], which puts that line first; the cut
 *   is counted in the run JSON (`promptPartCuts`).
 *
 * The budgets were set on the static parts measured with [PromptTokenEstimate] (V1 / V2, as
 * `PromptStaticPartsBudgetTest` printed them at #1637): procedure 592 / 640; STATION TOPOLOGY on vyhybna 357 / 138, on Červený
 * Újezd 3,073 / 396, on Praha 5,316 / 1,630; worked examples 221 to 238 / none; tool schemas 744 on vyhybna, 752 on
 * Červený Újezd, 748 on Praha / 595 on every station.
 * The V1 route block (until #1633 the code constant `MAX_ROUTE_SECTION_TOKENS`) is the part [PromptPart.ROUTES] of
 * 3,000, carved out of the V1 STATION TOPOLOGY budget (5,600 → 2,600), so the V1 sum is unchanged. A budget is bound
 * to `num_ctx` by the profile-load fit rule ([fits]), not scaled from it.
 *
 * [PromptTokenEstimate] alone is the uncalibrated fallback (factor 1.0); every budget reads [tokensOf], the estimate
 * through the profile's calibration on measured `prompt_eval_count` (#1637).
 *
 * @property surface The tool surface the budgets are read for.
 * @property tokenFactor The profile's calibration factor: measured `prompt_eval_count` per estimated token.
 */
class PromptBudget(
	val surface: ToolSurface,
	val tokenFactor: Double = 1.0
) {
	init {
		require(tokenFactor > 0 && tokenFactor.isFinite()) { "tokenFactor must be > 0 and finite, was $tokenFactor" }
	}

	/** The calibrated token count of [text]. */
	fun tokensOf(text: String): Int = ceil(PromptTokenEstimate.of(text) * tokenFactor).toInt()

	/** The budget of [part] on this surface. */
	fun budgetOf(part: PromptPart): Int = budgetOf(surface, part)

	/**
	 * Fails when a static part of [parts] is over its budget.
	 *
	 * @throws IllegalStateException naming every part over its budget, with its tokens and its budget.
	 */
	fun requireStaticPartsFit(parts: Map<PromptPart, String>) {
		val over =
			parts
				.filterKeys { it.isStatic }
				.mapValues { (_, text) -> tokensOf(text) }
				.filter { (part, tokens) -> tokens > budgetOf(part) }
		check(over.isEmpty()) {
			"The $surface prompt does not fit its part budget (Issue #1637): " +
				over.entries.joinToString("; ") { (part, tokens) -> "$part is $tokens tokens, budget ${budgetOf(part)}" }
		}
	}

	/**
	 * The lines of the dynamic list part [part] within its budget: [lines] whole when they fit, else the longest
	 * prefix that fits together with the left-out line [leftOutLine] (called with the number of lines left out),
	 * which ends the kept lines. The lines are measured joined by line breaks, as the cycle message renders them.
	 *
	 * A [header] the caller renders above the lines is measured with them, in the "fits whole" check and in the
	 * cut, so the rendered block stays within the budget; it is not part of the returned lines. A part whose
	 * header is counted in [PromptPart.CYCLE_FRAME] passes none.
	 */
	fun fitLines(
		part: PromptPart,
		lines: List<String>,
		header: String? = null,
		leftOutLine: (Int) -> String
	): FittedLines = fit(part, lines, header) { kept -> lines.take(kept) + leftOutLine(lines.size - kept) }

	/**
	 * Like [fitLines], but keeps the newest lines: [lines] (oldest first) whole when they fit, else the longest
	 * suffix that fits after the left-out line [leftOutLine], which starts the kept lines.
	 */
	fun fitNewestLines(
		part: PromptPart,
		lines: List<String>,
		leftOutLine: (Int) -> String
	): FittedLines = fit(part, lines, null) { kept -> listOf(leftOutLine(lines.size - kept)) + lines.takeLast(kept) }

	/**
	 * [lines] whole when they fit [part]'s budget, else [withLeftOut] of the most kept lines that fits; a [header]
	 * is measured above the lines in both checks.
	 */
	private fun fit(
		part: PromptPart,
		lines: List<String>,
		header: String?,
		withLeftOut: (kept: Int) -> List<String>
	): FittedLines {
		val limit = budgetOf(part)
		val tokensWithHeader = { body: List<String> -> tokensOf((listOfNotNull(header) + body).joinToString("\n")) }
		if (tokensWithHeader(lines) <= limit) return FittedLines(lines, 0)
		var kept = lines.size - 1
		while (kept > 0 && tokensWithHeader(withLeftOut(kept)) > limit) {
			kept--
		}
		return FittedLines(withLeftOut(kept), lines.size - kept)
	}

	/**
	 * The lines of a dynamic part after [fitLines] or [fitNewestLines].
	 *
	 * @property lines The lines to render, with the left-out line at the cut end when [cut].
	 * @property leftOut How many of the given lines were left out.
	 */
	data class FittedLines(
		val lines: List<String>,
		val leftOut: Int
	) {
		/** Whether any line was left out. */
		val cut: Boolean get() = leftOut > 0
	}

	companion object {
		private val V1_BUDGETS: Map<PromptPart, Int> =
			mapOf(
				PromptPart.PROCEDURE to 900,
				PromptPart.STATION_TOPOLOGY to 2_600,
				PromptPart.ROUTES to 3_000,
				PromptPart.WORKED_EXAMPLES to 400,
				PromptPart.TOOL_SCHEMAS to 900,
				PromptPart.CYCLE_HISTORY to 600,
				PromptPart.OUTCOME_LINES to 1_200,
				PromptPart.SKIPPED_TRAINS to 150,
				PromptPart.TRAINS to 2_400,
				PromptPart.YOUR_ROUTES to 0,
				PromptPart.CYCLE_FRAME to 250
			)

		// V2: no route block and no worked examples in the system prompt. YOUR ROUTES (#1249) took 300 of the trains'
		// 2,000: at the hand-built peak (24 trains, one route each, PromptPeakCheckTest) the block is 1,059 / 1,179 /
		// 1,239 tokens and the train list 1,399 / 1,483 / 1,479 on vyhybna / Červený Újezd / Praha. With the
		// ThinkingCap profile's num_predict of 8,192 the sum (8,100) leaves 92 tokens of its 16,384 num_ctx.
		private val V2_BUDGETS: Map<PromptPart, Int> =
			mapOf(
				PromptPart.PROCEDURE to 800,
				PromptPart.STATION_TOPOLOGY to 2_000,
				PromptPart.ROUTES to 0,
				PromptPart.WORKED_EXAMPLES to 0,
				PromptPart.TOOL_SCHEMAS to 800,
				PromptPart.CYCLE_HISTORY to 300,
				PromptPart.OUTCOME_LINES to 800,
				PromptPart.SKIPPED_TRAINS to 150,
				PromptPart.TRAINS to 1_700,
				PromptPart.YOUR_ROUTES to 1_300,
				PromptPart.CYCLE_FRAME to 250
			)

		/** The budget of [part] on [surface], in model tokens. */
		fun budgetOf(
			surface: ToolSurface,
			part: PromptPart
		): Int =
			when (surface) {
				ToolSurface.V1 -> V1_BUDGETS
				ToolSurface.V2 -> V2_BUDGETS
			}.getValue(part)

		/** The sum of the budgets of every part on [surface]. */
		fun totalOf(surface: ToolSurface): Long = PromptPart.entries.sumOf { budgetOf(surface, it).toLong() }

		/**
		 * Whether the budgets of [surface] plus the expected output [numPredict] (`null`: no cap, no output reserved)
		 * stay below [numCtx].
		 */
		fun fits(
			surface: ToolSurface,
			numCtx: Long,
			numPredict: Int?
		): Boolean = totalOf(surface) + (numPredict ?: 0) < numCtx
	}
}
