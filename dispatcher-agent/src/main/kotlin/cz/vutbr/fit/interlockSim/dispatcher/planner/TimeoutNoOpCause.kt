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
	 * SP2c.20/.22 repair-attempt wiring. `KoogAgentPlanAdapter` produces every other value (Issues
	 * #1342, #1413 and #1635). Counted under `SilentCycleCause.PARSE_ERROR` from schema 26 on.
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
	 * Since Issue #1635 it holds only the unparseable case: `KoogAgentPlanAdapter` reports it when the
	 * model's reply could not be parsed (tool-call arguments that are no JSON object, Ollama's own refusal to
	 * parse a tool call; see `InferenceFailureClassifier`), counted under `SilentCycleCause.PARSE_ERROR`. In
	 * files of schema 25 it also held the well-formed silent answer of Issue #1413, which is [NO_TOOL_CALL] now.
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
	CIRCUIT_OPEN,

	/**
	 * The model finished its answer without a tool call (Issue #1635): a well-formed silent answer on a station
	 * that is neither idle nor all-moving (ending 3 of the #1413 ruling), or a reply with neither text nor a tool
	 * call. Counted under `SilentCycleCause.NO_TOOL_CALL`. Appended after the older values.
	 */
	NO_TOOL_CALL,

	/**
	 * The transport to Ollama failed (Issue #1635): a refused or reset connection, an HTTP error status, a broken
	 * or unreadable response stream, in an inference or at agent creation. Counted under
	 * `SilentCycleCause.TRANSPORT`; carved out of `TickOutcome.LLM_EXCEPTION`.
	 */
	TRANSPORT,

	/**
	 * The agent's tool loop hit `maxAgentIterations` (Koog's `AIAgentMaxNumberOfIterationsReachedException`, Issue
	 * #1635). Counted under `SilentCycleCause.ITERATIONS_EXHAUSTED`; carved out of `TickOutcome.LLM_EXCEPTION`.
	 */
	ITERATIONS_EXHAUSTED
}
