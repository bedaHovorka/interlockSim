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
 * Categorises why a [TickOutcome.TIMEOUT_NOOP] tick occurred — i.e. why the harness applied a
 * safe do-nothing instead of a usable LLM result.
 *
 * Carried alongside [TickOutcome.TIMEOUT_NOOP] on [TickRecord] (never on any other
 * [TickOutcome] — see [TickRecord]'s invariant).
 *
 * @see TickOutcome
 * @see TickRecord
 * @since Issue #842 (Goal 10 SP2c.19 — tick-outcome taxonomy)
 */
enum class TimeoutNoOpCause {
	/**
	 * [kotlinx.coroutines.withTimeout] (or an equivalent per-tick deadline) expired before the
	 * LLM produced any response.
	 */
	DEADLINE_MISS,

	/**
	 * The LLM responded, the response was structurally parseable, but the single repair
	 * attempt still failed to turn it into a valid action set.
	 *
	 * Not emitted by any code path today. This value is forward-looking taxonomy for the
	 * SP2c.20/.22 repair-attempt wiring. `KoogAgentPlanAdapter` produces [DEADLINE_MISS],
	 * [EMPTY_UNPARSEABLE], [THINKING_TRUNCATED] and [CIRCUIT_OPEN] (Issues #1342 and #1413).
	 */
	UNREPAIRABLE_OUTPUT,

	/**
	 * The LLM response was empty or could not be parsed at all, so there was nothing to repair.
	 *
	 * This is also the cause that encodes the degraded half of the legacy `EMPTY_NO_TOOLS`
	 * split — see the "Historical" section of [TickOutcome]'s KDoc. An empty response can never
	 * be distinguished from a dead model without an explicit, mandatory `no_op` emission
	 * (SP2c.6), so it must never be scored as [TickOutcome.LLM_NO_OP].
	 *
	 * Since Issue #1413 `KoogAgentPlanAdapter` reports it for a silent LLM answer on a station that is not
	 * idle (no tool emission, no decision, not every train moving with a path ahead): with the rule fallback
	 * gone, no oracle can say that nothing was legal to do, so the silence is degraded, never a success.
	 */
	EMPTY_UNPARSEABLE,

	/**
	 * The generation was cut by the model profile's `num_predict` cap (Ollama `done_reason ==
	 * "length"`, read by `OllamaReplyObserver`) and the cycle emitted nothing (Issue #1342). For a
	 * thinking model the cap cuts thinking and content together, so nothing usable came back.
	 *
	 * Under R7 nothing acts after it: `KoogAgentPlanAdapter` does not retry the cycle (and has no
	 * rule fallback since #1413), and the circuit breaker counts it as a failure. A cut cycle that already
	 * emitted keeps its emissions and is classified by them, not by this cause.
	 */
	THINKING_TRUNCATED,

	/**
	 * The circuit breaker was OPEN, so `KoogAgentPlanAdapter` skipped the LLM call for the cycle (Issue #1413): no
	 * inference ran and nothing acts. Since #1413 removed the rule fallback, an open breaker gives only these silent
	 * cycles, counted under `SilentCycleCause.BREAKER_OPEN`. Appended last, so the stored names of the older values
	 * keep their place.
	 */
	CIRCUIT_OPEN
}
