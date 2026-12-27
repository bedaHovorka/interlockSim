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
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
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
			is HighLevelCommand.SetRoute -> {
				call("set_route", command.train, command.target, command.via?.let { "via $it" })
			}

			is HighLevelCommand.Reroute -> {
				call("reroute", command.train, command.target, command.via?.let { "via $it" })
			}

			is HighLevelCommand.CancelRoute -> {
				call("cancel_route", command.routeId, EMERGENCY_ARG.takeIf { command.emergency })
			}

			is HighLevelCommand.RenewRoute -> {
				call("renew_route", command.routeId)
			}

			is HighLevelCommand.HoldTrain -> {
				call("hold_train", command.train, command.forTrain, command.clearOf)
			}

			is HighLevelCommand.ReleaseHold -> {
				call("release_hold", command.train)
			}

			else -> {
				null
			}
		}

	/**
	 * The V2 call header of the emergency cancel the low-level [command] carries (Issue #1728): the same heading the
	 * tool's own result used. A low-level emergency cancel is always the emergency form, so the `, emergency` word is
	 * always here and there is no null arm to guard.
	 */
	fun emergencyCancelCall(command: LowLevelCommand.EmergencyCancel): String =
		call("cancel_route", command.routeId, EMERGENCY_ARG)

	/**
	 * The V2 tool call a V2 tool posted as the V1 [decision] (Issue #1630): `approve_train`, which V2 reuses from V1;
	 * `null` for any other decision.
	 */
	fun v2CallOf(decision: HighLevelCommand): String? =
		(decision as? HighLevelCommand.ApproveTrain)?.let { call("approve_train", it.train) }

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

	/**
	 * What came of the call of [outcome]: applied (with the route id), or its refusal. A route release ends with one
	 * of three end words (Issue #1630, the `refused` flag of #1258): [RELEASED], [DEFERRED] or, after its refusal
	 * body, [REFUSED_NOTHING_CHANGED]; the whole refused line stays within [MAX_REFUSAL_TOKENS].
	 */
	fun of(outcome: AppliedOutcome.CommandOutcome): String {
		val denial = outcome.denial
		return when {
			outcome.emergencyEnd != null -> emergencyLine(outcome.emergencyEnd, outcome.stopSignal)
			outcome.releaseEnd == AppliedOutcome.ReleaseEnd.REFUSED && denial != null -> refusedRelease(denial)
			denial != null -> refusal(denial)
			outcome.deferred || outcome.releaseEnd == AppliedOutcome.ReleaseEnd.DEFERRED -> DEFERRED
			outcome.releaseEnd == AppliedOutcome.ReleaseEnd.RELEASED -> RELEASED
			outcome.routeId != null -> "applied — route ${outcome.routeId}."
			else -> "applied."
		}
	}

	/**
	 * What an emergency cancel did (Issue #1728; ADR part 2 §2.6): the signal is at STOP; then what became of the
	 * release half. The refused half names its code and class, which are always `RELEASE_REFUSED` and `WAIT` here
	 * (rows E2 and E3), and that the STOP stands.
	 */
	private fun emergencyLine(
		end: AppliedOutcome.EmergencyEnd,
		stopSignal: String?
	): String =
		when (end) {
			AppliedOutcome.EmergencyEnd.RELEASED -> {
				"signal at STOP; route released."
			}

			AppliedOutcome.EmergencyEnd.DEFERRED -> {
				"signal at STOP; route deferred (blocks kept)."
			}

			AppliedOutcome.EmergencyEnd.RELEASE_REFUSED -> {
				"signal at STOP; release $EMERGENCY_RELEASE_REFUSED."
			}

			AppliedOutcome.EmergencyEnd.KEPT_ENTERED -> {
				// checkNotNull: the producer stamps KEPT_ENTERED only from a commit that always names its signal.
				"signal ${echo(checkNotNull(stopSignal))} at STOP; route kept: train inside, " +
					"release $EMERGENCY_RELEASE_REFUSED."
			}
		}

	private const val EMERGENCY_RELEASE_REFUSED = "refused (RELEASE_REFUSED, WAIT)"

	/** The outcome line of a call the operator rejected in its SEMI_AUTO row (Issue #1630): not a denial. */
	fun lineOf(outcome: AppliedOutcome.OperatorRejected): String = "${outcome.call}: $REJECTED_BY_OPERATOR"

	/** The end of a route release that freed every block (Issue #1630). */
	const val RELEASED: String = "released."

	/** The end of a route release whose signals went to STOP while blocks were kept (Issue #1630). */
	const val DEFERRED: String = "deferred (signals reset, blocks kept)."

	/** The end word of a refused route release (Issue #1630): nothing changed. */
	const val REFUSED_NOTHING_CHANGED: String = "refused (nothing changed)."

	/** The line of a call the operator rejected (Issue #1630; #1619 ruling F4): not a denial, no code. */
	const val REJECTED_BY_OPERATOR: String = "rejected by operator."

	/**
	 * A refused route release (`RELEASE_REFUSED`, Issue #1630): code and class, the cut point the kernel named, if
	 * any, and when it clears, then [REFUSED_NOTHING_CHANGED]. The kernel's own detail is over the cap, so the line
	 * says it in the V2 words.
	 *
	 * The words are tied to the one cause the kernel refuses a release for (#1258): the route cannot be cut where the
	 * train stands, and the refusal clears when the train moves. They do not read the denial's detail; a kernel
	 * refusal for another cause needs its own words here, or this line would tell the model the wrong cause.
	 */
	private fun refusedRelease(denial: Denial): String {
		val at = denial.conflictAt?.let { " (at ${it.name})" }.orEmpty()
		val detail = "cannot cut where the train stands$at; clears when it moves"
		val short = Denial.Plain(denial.code, detail, conflictAt = denial.conflictAt)
		val suffix = " — $REFUSED_NOTHING_CHANGED"
		return refusal(short, MAX_REFUSAL_TOKENS - PromptTokenEstimate.of(suffix)) + suffix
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
			denial == null -> {
				if (parts.isEmpty()) "applied." else fitted("applied — ", parts, MAX_GRANTED_LINE_TOKENS - header)
			}

			parts.isEmpty() -> {
				refusal(denial)
			}

			else -> {
				refusedParent({ refusal(denial, it) }, parts, MAX_REFUSED_LINE_TOKENS - header)
			}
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
		val label = alternativesLabel(denial)
		val over = { PromptTokenEstimate.of(body(head, detail, alternatives, label)) > cap }
		while (alternatives.size > 1 && over()) alternatives = alternatives.dropLast(1)
		while (over()) {
			val words = detail.split(' ')
			val longest = words.indices.maxBy { PromptTokenEstimate.of(words[it]) }
			if (PromptTokenEstimate.of(words[longest]) <= MAX_WHOLE_WORD_TOKENS) break
			detail = words.mapIndexed { i, word -> if (i == longest) echo(word) else word }.joinToString(" ")
		}
		if (over()) {
			val room = cap - PromptTokenEstimate.of(body(head, "", alternatives, label)) - 1
			detail = cut(detail, maxOf(1, room))
		}
		return body(head, detail, alternatives, label)
	}

	/**
	 * The detail of [denial] as a V2 line shows it: a `PRECONDITION_CHANGED` detail without its tick prefix
	 * ([PreconditionChangedText.tailOf]; a line names no tick, as a stale refusal does not), any other as it is.
	 */
	private fun detailOf(denial: Denial): String =
		when {
			denial is Denial.PreconditionChanged -> PreconditionChangedText.tailOf(denial.detail)
			denial.code == DenialCode.NO_ROUTE_EXISTS -> NO_SWITCH_LEGAL_ROUTE
			else -> denial.detail
		}

	/**
	 * How a V2 line names `NO_ROUTE_EXISTS` (Issue #1630): the search found no switch-legal route (#1385). The call
	 * header already names the target, so the port's `No path exists: A → B` is not repeated and the room goes to
	 * the facing signals.
	 */
	private const val NO_SWITCH_LEGAL_ROUTE = "no switch-legal route to this target"

	/**
	 * The label of the alternatives (#1463 Q5): `try:`, or for `NO_ROUTE_EXISTS` and `ROUTE_SEARCH_INCONCLUSIVE`
	 * the facing-signal hint of #1402 (Issue #1630): the signals facing the train, a shorter hop.
	 */
	private fun alternativesLabel(denial: Denial): String =
		if (denial.code in FACING_SIGNAL_CODES) FACING_SIGNAL_LABEL else TRY_LABEL

	/** The usual alternatives label. */
	internal const val TRY_LABEL: String = "; try: "

	/** The facing-signal hint of #1402 (Issue #1630). */
	internal const val FACING_SIGNAL_LABEL: String = "; try a facing signal: "

	private val FACING_SIGNAL_CODES = setOf(DenialCode.NO_ROUTE_EXISTS, DenialCode.ROUTE_SEARCH_INCONCLUSIVE)

	private fun head(denial: Denial): String = "REFUSED (${denial.code.name}, ${denial.denialClass.name})"

	private fun body(
		head: String,
		detail: String,
		alternatives: List<String>,
		label: String = TRY_LABEL
	): String =
		"$head — $detail" +
			alternatives
				.takeIf { it.isNotEmpty() }
				?.joinToString(", ", prefix = label)
				.orEmpty()
}
