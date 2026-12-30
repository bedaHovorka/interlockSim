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

/**
 * Which revision of the DISPATCHER system prompt [KoogAgentFactory] assembles (#834, SP2c.11).
 *
 * ## Why a selectable variant instead of an edit
 *
 * The prompt PR #896 landed works: it took journeys per run from 0 to 1-3 and removed the
 * iteration-exhaustion failure mode entirely. A revision of a working prompt cannot be *asserted*
 * to be better — the only honest way to decide is to run both against the same grid and compare
 * measured rates. This enum is that A/B seam: it is a sweep axis
 * ([cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepAxes.promptVariant]), it is recorded in every
 * run JSON ([cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters.promptVariant]), and
 * [cz.vutbr.fit.interlockSim.dispatcher.planner.RunReportAggregator] already splits report rows by
 * it, so two cells differing only in variant never merge into one measured number.
 *
 * Nothing in this codebase claims [REVISED] is an improvement on its own — the sweep does. The
 * sweep has now run (#834; evidence restated in docs/GOAL_10_SP2C14_RELIABILITY_REPORT.md §12.1),
 * REVISED ships as the committed default
 * through the model profile (`dispatcher-model-profiles.properties`, `<profileId>.promptVariant=REVISED`,
 * Issue #1587), and
 * [DEFAULT] stays [BASELINE] only as the parse-failure safety net, not the shipped default.
 *
 * @since Issue #834 (SP2c.11 — prompt rebuild as a swept parameter)
 */
enum class PromptVariant {
	/**
	 * The prompt exactly as PR #896 shipped it, byte for byte.
	 *
	 * This is the control arm, and its stability is a hard contract: `KoogAgentFactoryTest`'s
	 * pinned-phrase assertions all run against this variant unchanged, so any edit to the baseline
	 * text fails a test rather than silently moving the measurement's zero point.
	 */
	BASELINE,

	/**
	 * The #834 revision: same properties, fewer tokens, plus an explicit empty-station idle path.
	 *
	 * Every difference from [BASELINE] is motivated by a recorded measurement — see
	 * [KoogAgentFactory.buildRevisedSystemPrompt]'s KDoc, which lists each change against the run
	 * data that asked for it. No property that was bought with a measured failure was dropped.
	 */
	REVISED,

	/**
	 * [REVISED]'s instruction text, byte for byte, with worked examples taken from the station's
	 * structure instead of the alphabetical guess (Issue #1301, the A/B arm against [REVISED]).
	 *
	 * The examples are one real journey: the train enters at an InOut, its home signal reserves to
	 * the next signal, and that signal reserves on to the train's own exit — every hop a target the
	 * interlocking itself offers ([WorkedExampleSource.STRUCTURAL], [StationTopology.entryJourney]).
	 * Origin, target and destination of the examples change together, so the arm measures
	 * "structural vs alphabetical examples", not one name.
	 */
	REVISED_STRUCTURAL,

	/**
	 * The V2 prompt, the minimum (Issue #1588; agent-architect, 2026-12-08): [REVISED]'s framing with the V2 tool
	 * procedure. It names no `request_route` and no `from` argument; the NEXT SECTION of an active train is
	 * offered as a `set_route` target. Its surface is [ToolSurface.V2], the ADR's eight tools (Issue #1639). The first
	 * V2 variant (agent-architect ruling, 2026-12-13, amended by #1804): `-Dinterlocksim.dispatcher.promptVariant=V2`
	 * selects it, and the provisional ThinkingCap profile ships it; the default profile stays V1 (V2 for `qwen2.5` is
	 * Goal 9C). A second one, [V2_REAL_CALLS], came with #1804.
	 */
	V2,

	/**
	 * [V2] with a cycle message that asks for real tool calls (Issue #1804). The system prompt is byte-equal to [V2].
	 * The cycle message differs in three points ([CycleMessageRenderer]): a last line that says that a call written in
	 * the reply text does nothing, no block of the trains with no accepted route request, and an approve reminder
	 * without the call notation. No default and no profile selects it; a run selects it by name.
	 *
	 * Evidence and state: #1804.
	 *
	 * Every active train has its own line unless the TRAINS budget cuts active trains, which needs about 20 or more.
	 */
	V2_REAL_CALLS;

	/** Whether the cycle message is the one of [V2_REAL_CALLS]. */
	val asksForRealToolCalls: Boolean
		get() = this == V2_REAL_CALLS

	/**
	 * The tool surface this variant's prompt describes (Issue #1588): [ToolSurface.V2] for [V2] and [V2_REAL_CALLS],
	 * else [ToolSurface.V1].
	 */
	val toolSurface: ToolSurface
		get() =
			when (this) {
				BASELINE, REVISED, REVISED_STRUCTURAL -> ToolSurface.V1
				V2, V2_REAL_CALLS -> ToolSurface.V2
			}

	companion object {
		/**
		 * The variant used when no value is recognized — the parse-failure fallback, **not** the
		 * shipped default.
		 *
		 * [BASELINE] on purpose: a malformed or absent `promptVariant` value (bad `-D` flag, missing
		 * or typo'd key in `dispatcher-defaults.properties`) must reproduce the behaviour that
		 * already exists rather than silently switch the prompt, so a broken config never masquerades
		 * as a measurement of [REVISED]. The shipped default is set in
		 * `dispatcher-defaults.properties` (`=REVISED`, per the sweep); this constant is only what
		 * that file's value is replaced with when parsing it fails.
		 */
		val DEFAULT: PromptVariant = BASELINE

		/**
		 * Parses a variant name, or returns `null` when [raw] names no known variant.
		 *
		 * Returns `null` rather than throwing or defaulting internally so the caller keeps ownership
		 * of the fallback *and its WARN* — [cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig]
		 * routes this through the same `parseOrDefault` helper every other knob uses, which is what
		 * makes a malformed `-DpromptVariant=…` behave like every other malformed `-D`: logged, then
		 * ignored, never an aborted run.
		 *
		 * Matching is case-insensitive and ignores surrounding whitespace: the value travels through
		 * a shell command line and a `.properties` file, and `revised` failing where `REVISED`
		 * succeeds would cost an unattended sweep for no measurement reason.
		 */
		fun parse(raw: String?): PromptVariant? {
			val name = raw?.trim().orEmpty()
			if (name.isEmpty()) return null
			return entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
		}
	}
}
