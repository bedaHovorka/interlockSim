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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.PreconditionChangedText

/**
 * The text of a V2 tool call's outcome line and of its tool results (Issue #1588; ADR part 2 §2.3): the call as the
 * model made it ([callOf]), and what came of it ([of]). A refusal follows the #1463 Q5 shape, code and class, the
 * detail, and at most three alternatives; a stale refusal names its code and class only (ADR part 1 §3.2).
 *
 * @since Issue #1588
 */
object CommandOutcomeText {
	/** At most this many alternatives in a refusal line (ADR part 2 §2.3). */
	const val MAX_ALTERNATIVES: Int = 3

	/** ADR part 2 §2.3: a refusal body is at most this many tokens ([PromptTokenEstimate.of]). */
	const val MAX_REFUSAL_TOKENS: Int = 35

	/** An echoed call argument over this many tokens is cut (ADR part 2 §2.3, amendment 2). */
	const val MAX_ECHO_TOKENS: Int = 8

	/** The most tokens an over-long echoed argument keeps before its `…`. */
	const val ECHO_KEEP_TOKENS: Int = 6

	/** ADR part 2 §2.3: a granted outcome line, call header included, is at most this many tokens. */
	const val MAX_GRANTED_LINE_TOKENS: Int = 55

	/** ADR part 2 §2.3: a refused outcome line, call header included, is at most this many tokens. */
	const val MAX_REFUSED_LINE_TOKENS: Int = 65

	/** A detail word over this many tokens (a route key; a section id is about 13) is cut first ([refusal]). */
	private const val MAX_WHOLE_WORD_TOKENS: Int = 16

	/** What a refused parent line ([ofParent]) still changed keeps at least this many tokens. */
	private const val MIN_CHANGED_TOKENS: Int = 9

	/** A part of a parent line ([ofParent]) is never cut below this many tokens. */
	private const val MIN_PART_TOKENS: Int = 6

	/**
	 * The V2 tool call [command] stands for, with the model's own arguments; `null` for a V1 command. A long argument
	 * is cut ([echo]), so a full route key the model typed as `via` does not fill the line.
	 */
	fun callOf(command: HighLevelCommand): String? =
		when (command) {
			is HighLevelCommand.SetRoute -> call("set_route", command.train, command.target, command.via?.let { "via $it" })
			is HighLevelCommand.Reroute -> call("reroute", command.train, command.target, command.via?.let { "via $it" })
			is HighLevelCommand.CancelRoute ->
				call("cancel_route", command.routeId, EMERGENCY_ARG.takeIf { command.emergency })
			is HighLevelCommand.RenewRoute -> call("renew_route", command.routeId)
			is HighLevelCommand.HoldTrain -> call("hold_train", command.train, command.forTrain, command.clearOf)
			is HighLevelCommand.ReleaseHold -> call("release_hold", command.train)
			else -> null
		}

	/** How a call header shows `emergency = true` of `cancel_route` (KTL B2). */
	private const val EMERGENCY_ARG = "emergency"

	private fun call(
		tool: String,
		vararg arguments: String?
	): String = arguments.filterNotNull().joinToString(", ", prefix = "$tool(", postfix = ")") { echo(it) }

	/**
	 * [argument] as echoed in a call header: over [MAX_ECHO_TOKENS] tokens ([PromptTokenEstimate.of]) it is cut to
	 * its longest prefix of at most [ECHO_KEEP_TOKENS] tokens and `…` (ADR part 2 §2.3, amendment 2 of 2026-12-14).
	 * The cut counts tokens, not characters: the estimate counts every digit and punctuation mark, so the 15
	 * characters of a section id `(60,20)-(61,20)` are 13 tokens, and 20 characters of a route key about 14.
	 */
	fun echo(argument: String): String =
		if (PromptTokenEstimate.of(argument) <= MAX_ECHO_TOKENS) argument else cut(argument, ECHO_KEEP_TOKENS)

	/** The longest prefix of [text] of at most [keepTokens] tokens ([PromptTokenEstimate.of]), and `…`. */
	private fun cut(
		text: String,
		keepTokens: Int
	): String {
		var kept = 1
		while (kept < text.length && PromptTokenEstimate.of(text.take(kept + 1)) <= keepTokens) kept++
		return text.take(kept) + "…"
	}

	/** What came of the call of [outcome]: applied (with the route id or the deferral), or its refusal. */
	fun of(outcome: AppliedOutcome.CommandOutcome): String {
		val denial = outcome.denial
		return when {
			denial != null -> refusal(denial)
			outcome.deferred -> "signal at STOP, release deferred; the approach-locked sections stay reserved."
			outcome.routeId != null -> "applied — route ${outcome.routeId}."
			else -> "applied."
		}
	}

	/**
	 * What came of a V2 call of several low-level commands (Issue #1639; a `reroute` is a release and a set): what
	 * its carried-out parts changed, and its first refusal, if any. A refused `reroute` whose release went through
	 * names the released route: the signal shows STOP and nothing is set again.
	 *
	 * The line, the call header ([AppliedOutcome.ParentOutcome.call]) included, stays within
	 * [MAX_GRANTED_LINE_TOKENS] or [MAX_REFUSED_LINE_TOKENS] (KTL review B5): a part that names a section list,
	 * the blocks a deferred release kept, can grow with the route, so the longest part is cut by tokens until the
	 * line fits, each part keeping at least [MIN_PART_TOKENS].
	 */
	fun ofParent(outcome: AppliedOutcome.ParentOutcome): String {
		val header = outcome.call?.let { PromptTokenEstimate.of(it) + 1 } ?: 0
		val parts = outcome.stillChanged
		val denial = outcome.denial
		val brokenChain = outcome.firstRefusedTo?.let { refusedTo -> outcome.standsAt?.let { refusedTo to it } }
		if (denial != null && brokenChain != null) {
			// Issue #1639: a chain that broke names the route refused and where the train stops; the kernel's detail
			// would not fit the refused-line cap with long names (ADR part 2 §2.3), so the code and class stand alone.
			// What the earlier parts still changed follows (review of row b): the prompt says a refused call changed
			// nothing unless its line says "still changed".
			val broken = { cap: Int -> brokenChain(denial, brokenChain.first, brokenChain.second, cap) }
			return if (parts.isEmpty()) {
				"${broken(MAX_REFUSAL_TOKENS - 1)}."
			} else {
				refusedParent(broken, parts, MAX_REFUSED_LINE_TOKENS - header)
			}
		}
		return when {
			denial == null ->
				if (parts.isEmpty()) "applied." else fitted("applied — ", parts, MAX_GRANTED_LINE_TOKENS - header)
			parts.isEmpty() -> refusal(denial)
			else -> refusedParent({ refusal(denial, it) }, parts, MAX_REFUSED_LINE_TOKENS - header)
		}
	}

	/**
	 * The body of a broken chain within [cap] tokens: the route refused ([refusedTo]) and the signal the train stops
	 * at ([standsAt]); over the cap both names are cut as echoed arguments are ([echo]), then the end.
	 */
	private fun brokenChain(
		denial: Denial,
		refusedTo: String,
		standsAt: String,
		cap: Int
	): String {
		val text = { to: String, at: String -> "${head(denial)} — to $to not set, stops at $at" }
		val whole = text(refusedTo, standsAt)
		if (PromptTokenEstimate.of(whole) <= cap) return whole
		val echoed = text(echo(refusedTo), echo(standsAt))
		return if (PromptTokenEstimate.of(echoed) <= cap) echoed else cut(echoed, cap - 1)
	}

	/**
	 * A refused parent whose carried-out [parts] changed something, within [budget] tokens: what changed is sized
	 * first, cut to at least [MIN_CHANGED_TOKENS] (the released route must stay visible, its signal shows STOP),
	 * and the [refusal] body, given its cap, takes the rest, at most [MAX_REFUSAL_TOKENS].
	 */
	private fun refusedParent(
		refusal: (cap: Int) -> String,
		parts: List<String>,
		budget: Int
	): String {
		val label = "; still changed: "
		val partsRoom = maxOf(MIN_CHANGED_TOKENS, budget - MAX_REFUSAL_TOKENS - PromptTokenEstimate.of("$label."))
		val changed = closed(fitted("", parts, partsRoom).removeSuffix("."))
		val refusalRoom = budget - PromptTokenEstimate.of("$label$changed")
		return "${refusal(minOf(MAX_REFUSAL_TOKENS, refusalRoom))}$label$changed"
	}

	/** [text] with its closing `.`, unless a cut already ends it with `…`. */
	private fun closed(text: String): String = if (text.endsWith("…")) text else "$text."

	/** [prefix], [parts] joined with `; ` and a closing `.`, the longest part cut while it is over [budget] tokens. */
	private fun fitted(
		prefix: String,
		parts: List<String>,
		budget: Int
	): String {
		val shown = parts.toMutableList()
		val line = { closed("$prefix${shown.joinToString("; ")}") }
		var over = PromptTokenEstimate.of(line()) - budget
		while (over > 0) {
			val longest = shown.indices.maxBy { PromptTokenEstimate.of(shown[it]) }
			val size = PromptTokenEstimate.of(shown[longest])
			if (size <= MIN_PART_TOKENS) break
			shown[longest] = cut(shown[longest], maxOf(MIN_PART_TOKENS - 1, size - over - 1))
			over = PromptTokenEstimate.of(line()) - budget
		}
		return line()
	}

	/**
	 * One refusal body: `REFUSED (CODE, CLASS) — detail; try: a, b, c`. At most [MAX_ALTERNATIVES] alternatives in
	 * their fixed order; while the body is over [MAX_REFUSAL_TOKENS] ([PromptTokenEstimate.of]) the last one is
	 * dropped, down to one (ADR part 2 §2.3, amendment of 2026-12-14). The cap is never raised.
	 *
	 * The detail is the V2 one ([detailOf]). A detail the kernel or a port built at the drain (KTL review B5) can
	 * still be over the cap with one alternative left: then each word over [MAX_WHOLE_WORD_TOKENS] tokens, a route
	 * key, is cut as an echoed argument is ([echo]), the longest first, and only then the detail's end. A section
	 * id (about 13 tokens) stays whole, so a cut end drops the trailing words, not the section the refusal names.
	 * The translator's own refusals fit without a cut, which `ToolResultSizeTripwireTest` pins.
	 */
	fun refusal(denial: Denial): String = refusal(denial, MAX_REFUSAL_TOKENS)

	/** [refusal] within [cap] tokens; a refused parent line ([ofParent]) gives less than [MAX_REFUSAL_TOKENS]. */
	private fun refusal(
		denial: Denial,
		cap: Int
	): String {
		val head = head(denial)
		if (denial is Denial.Stale) return "$head — planned on an older state of the station; plan it again."
		var alternatives = denial.alternatives.take(MAX_ALTERNATIVES)
		var detail = detailOf(denial)
		val over = { PromptTokenEstimate.of(body(head, detail, alternatives)) > cap }
		while (alternatives.size > 1 && over()) alternatives = alternatives.dropLast(1)
		while (over()) {
			val words = detail.split(' ')
			val longest = words.indices.maxBy { PromptTokenEstimate.of(words[it]) }
			if (PromptTokenEstimate.of(words[longest]) <= MAX_WHOLE_WORD_TOKENS) break
			detail = words.mapIndexed { i, word -> if (i == longest) echo(word) else word }.joinToString(" ")
		}
		if (over()) {
			val room = cap - PromptTokenEstimate.of(body(head, "", alternatives)) - 1
			detail = cut(detail, maxOf(1, room))
		}
		return body(head, detail, alternatives)
	}

	/**
	 * The detail of [denial] as a V2 line shows it: a `PRECONDITION_CHANGED` detail without its tick prefix
	 * ([PreconditionChangedText.tailOf]; a line names no tick, as a stale refusal does not), any other as it is.
	 */
	private fun detailOf(denial: Denial): String =
		if (denial is Denial.PreconditionChanged) PreconditionChangedText.tailOf(denial.detail) else denial.detail

	private fun head(denial: Denial): String = "REFUSED (${denial.code.name}, ${denial.denialClass.name})"

	private fun body(
		head: String,
		detail: String,
		alternatives: List<String>
	): String =
		"$head — $detail" +
			alternatives
				.takeIf { it.isNotEmpty() }
				?.joinToString(", ", prefix = "; try: ")
				.orEmpty()
}
