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

/**
 * The terms of the per-run pass rule [RunReportAggregator.runPassed], each by the name the campaign report shows for a
 * run that fails it (Issue #1726). The one source of [RunReportAggregator.runPassed] and of the report's failed-term
 * cell, so the two cannot disagree. See [RunReportAggregator.runPassed] for why the rule-based arm and the
 * no-dispatcher arm are exempt from the actionable-rate term, and why an example without an exit bar and an absent exit
 * count cannot fail the exit term.
 *
 * @since Issue #1726 (Goal 9B SP10)
 */
internal object RunPassTerms {
	/** The `completedNaturally` term. */
	const val TERM_COMPLETED_NATURALLY = "completedNaturally"

	/** The `!terminalFallbackEngaged` term. */
	const val TERM_TERMINAL_FALLBACK = "terminalFallbackEngaged"

	/** The clean term ([RunReportAggregator.cleanTermPassed]). */
	const val TERM_CLEAN = "cleanTerm"

	/** The actionable-rate term. */
	const val TERM_ACTIONABLE_RATE = "actionableRate"

	/** The exit term. */
	const val TERM_EXIT = "exitTerm"

	/** The gate cell of an arm or cell of a single run: the gate judges at least 10 runs, so one run has no verdict. */
	const val GATE_SINGLE_RUN = "n/a (1 run)"

	/** The terms of [snapshot] that fail, in the order of the pass rule; empty exactly when the run passes. */
	fun failed(
		snapshot: DispatcherRunSnapshot,
		cleanTermPassed: (DispatcherRunSnapshot) -> Boolean
	): List<String> =
		listOfNotNull(
			TERM_COMPLETED_NATURALLY.takeUnless { snapshot.completedNaturally },
			TERM_TERMINAL_FALLBACK.takeIf { snapshot.terminalFallbackEngaged },
			TERM_CLEAN.takeUnless { cleanTermPassed(snapshot) },
			TERM_ACTIONABLE_RATE.takeUnless { actionableRateAcceptable(snapshot) },
			TERM_EXIT.takeUnless { railwayOutcomeAcceptable(snapshot) }
		)

	private fun actionableRateAcceptable(snapshot: DispatcherRunSnapshot): Boolean =
		snapshot.arm == DispatcherArm.RULE_BASED ||
			!snapshot.arm.hasDispatcher ||
			snapshot.actionableTickRate >= RunReportAggregator.MIN_ACTIONABLE_RATE

	private fun railwayOutcomeAcceptable(snapshot: DispatcherRunSnapshot): Boolean {
		val bar = ExitPassBars.barFor(snapshot.example) ?: return true
		val exited = snapshot.railwayOutcome.trainsExited ?: return true
		return exited - (snapshot.railwayOutcome.wrongExits ?: 0L) >= bar
	}
}
