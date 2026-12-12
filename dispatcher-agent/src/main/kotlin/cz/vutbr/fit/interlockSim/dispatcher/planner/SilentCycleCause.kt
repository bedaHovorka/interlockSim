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
 * The cause of a silent dispatcher cycle (Issue #1476, the silent-cycle table of #1475 §1b.1). A silent
 * cycle is not a counted action and does not break a clean run; the run record holds how many there were
 * per cause in [DispatcherRunSnapshot.silentCyclesByCause]. Each silent cycle goes under exactly one cause.
 *
 * The causes are read from existing keys of [DispatcherRunSnapshot.ticksByOutcome] and
 * [DispatcherRunSnapshot.timeoutNoOpByCause], by name, so [THINKING_TRUNCATED] counts #1342's
 * `TimeoutNoOpCause.THINKING_TRUNCATED` cycles without a reference to that enum here.
 *
 * Since Issue #1413 the LLM runtime has no rule fallback: every cycle that ends without a command is silent
 * and nothing acts in it. Open point O3 of #1475 is decided there (traffic-simulation-expert ruling, option A):
 * an LLM exception and an open-breaker skip each get their own cause, [EXCEPTION] and [BREAKER_OPEN], so a run
 * JSON tells a failed model from one the breaker held back. A later leaf (SP11.5) may split [EMPTY_PLAN] and
 * [EXCEPTION] further, with a mapping that covers every case; [BREAKER_OPEN] stays as it is.
 *
 * Each cause names the run JSON schema from which a file must carry its key ([sinceSchema]), read by
 * [CleanRunRule], so a file written before a cause existed is still judged.
 *
 * @property sinceSchema The run JSON schema that introduced this cause's `silentCyclesByCause` key.
 * @since Issue #1476 (Goal 9B SP5.3)
 */
enum class SilentCycleCause(
	val sinceSchema: Int
) {
	/**
	 * [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.DEADLINE_MISS]. A timed-out cycle that already posted
	 * an emergency command is not counted here: it is not silent, and its emergency commands are `LLM`
	 * actions (ADR part 1 §3.2; its cycle-outcome key is spelled in [CleanRunRule]).
	 */
	TIMEOUT(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE),

	/**
	 * [TickOutcome.TIMEOUT_NOOP] cut by the `num_predict` cap (`done_reason=length`), the #1342 sub-cause
	 * `THINKING_TRUNCATED` of `TIMEOUT_NOOP`; never also counted as [TIMEOUT]. A cut cycle that already
	 * emitted a command is not silent: its commands are `LLM` actions.
	 */
	THINKING_TRUNCATED(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE),

	/**
	 * An empty plan: [TimeoutNoOpCause.EMPTY_UNPARSEABLE] and [TimeoutNoOpCause.UNREPAIRABLE_OUTPUT], and the
	 * outcomes [TickOutcome.LLM_SILENT_ALL_MOVING] and [TickOutcome.LLM_SILENT_NONACTIONABLE]. Since #1413 a
	 * silent answer on a station that is not idle is `EMPTY_UNPARSEABLE`; `LLM_SILENT_NONACTIONABLE` has no
	 * producer any more and is read only from older files.
	 */
	EMPTY_PLAN(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE),

	/** An LLM `no_op` cycle, [TickOutcome.LLM_NO_OP]. */
	NO_OP(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE),

	/**
	 * [TickOutcome.LLM_EXCEPTION]: the LLM path threw (after its one retry), or the agent could not be created
	 * (Issue #1413). The catch-all for an inference that failed by an exception.
	 */
	EXCEPTION(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES),

	/**
	 * [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.CIRCUIT_OPEN]: the circuit breaker was open and the LLM
	 * was not called (Issue #1413).
	 */
	BREAKER_OPEN(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES);

	companion object {
		/** The silent cycles of a run by cause, every cause present, from its two string-keyed tick maps. */
		fun countsFrom(
			ticksByOutcome: Map<String, Long>,
			timeoutNoOpByCause: Map<String, Long>
		): Map<String, Long> {
			fun outcome(value: TickOutcome) = ticksByOutcome[value.name] ?: 0L

			fun cause(name: String) = timeoutNoOpByCause[name] ?: 0L
			return mapOf(
				TIMEOUT.name to cause(TimeoutNoOpCause.DEADLINE_MISS.name),
				THINKING_TRUNCATED.name to cause(THINKING_TRUNCATED.name),
				EMPTY_PLAN.name to
					cause(TimeoutNoOpCause.EMPTY_UNPARSEABLE.name) + cause(TimeoutNoOpCause.UNREPAIRABLE_OUTPUT.name) +
					outcome(TickOutcome.LLM_SILENT_ALL_MOVING) + outcome(TickOutcome.LLM_SILENT_NONACTIONABLE),
				NO_OP.name to outcome(TickOutcome.LLM_NO_OP),
				EXCEPTION.name to outcome(TickOutcome.LLM_EXCEPTION),
				BREAKER_OPEN.name to cause(TimeoutNoOpCause.CIRCUIT_OPEN.name)
			)
		}
	}
}
