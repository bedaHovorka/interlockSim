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

	/** The V2 tool call [command] stands for, with the model's own arguments; `null` for a V1 command. */
	fun callOf(command: HighLevelCommand): String? =
		when (command) {
			is HighLevelCommand.SetRoute ->
				"set_route(${command.train}, ${command.target}${command.via?.let { ", via $it" }.orEmpty()})"
			is HighLevelCommand.CancelRoute -> "cancel_route(${command.routeId})"
			is HighLevelCommand.RenewRoute -> "renew_route(${command.routeId})"
			else -> null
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

	/** One refusal line: `REFUSED (CODE, CLASS) — detail; try: a, b, c`. */
	fun refusal(denial: Denial): String {
		val head = "REFUSED (${denial.code.name}, ${denial.denialClass.name})"
		if (denial is Denial.Stale) return "$head — planned on an older state of the station; plan it again."
		val alternatives =
			denial.alternatives
				.take(MAX_ALTERNATIVES)
				.takeIf { it.isNotEmpty() }
				?.joinToString(", ", prefix = "; try: ")
				.orEmpty()
		return "$head — ${denial.detail}$alternatives"
	}
}
