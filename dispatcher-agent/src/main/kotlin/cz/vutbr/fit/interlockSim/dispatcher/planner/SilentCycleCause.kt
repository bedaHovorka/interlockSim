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
 * [DispatcherRunSnapshot.timeoutNoOpByCause], by name ([countsFrom]), so the run JSON needs no third map.
 *
 * Since Issue #1413 the LLM runtime has no rule fallback: every cycle that ends without a command is silent
 * and nothing acts in it. Open point O3 of #1475 is decided there (traffic-simulation-expert ruling, option A):
 * an LLM exception and an open-breaker skip each get their own cause, [EXCEPTION] and [BREAKER_OPEN], so a run
 * JSON tells a failed model from one the breaker held back. Issue #1635 (SP11.5, decision 6 of that ruling)
 * splits [EMPTY_PLAN] into [NO_TOOL_CALL] and [PARSE_ERROR], and carves [TRANSPORT] and [ITERATIONS_EXHAUSTED]
 * out of [EXCEPTION], which stays the catch-all for every other exception. [BREAKER_OPEN] stays as it is.
 *
 * Each cause names the run JSON schema from which a file must carry its key ([sinceSchema]) and, for a
 * retired cause, the last schema that carried it ([lastSchema]), read by [CleanRunRule], so a file written
 * before or after a cause existed is still judged.
 *
 * ## The mapping (Issue #1635)
 *
 * Every source key maps to exactly one cause, or to no cause when the cycle is not silent. The table is
 * the written rule; [ofOutcome] and [ofTimeoutNoOpCause] are its code, and `SilentCycleCauseMappingTest`
 * fails when a [TickOutcome] or [TimeoutNoOpCause] key is missing here or maps differently in code. A
 * [TickOutcome.TIMEOUT_NOOP] tick is counted by its [TimeoutNoOpCause] only, never by its outcome key.
 *
 * | Source key | Cause (schema 42 on) | Cause (schema 17-41) |
 * |---|---|---|
 * | `ticksByOutcome[LLM_ACTIONS]` | not silent | not silent |
 * | `ticksByOutcome[LLM_NO_OP]` | NO_OP | NO_OP |
 * | `ticksByOutcome[LLM_REPAIRED]` | not silent | not silent |
 * | `ticksByOutcome[LLM_SILENT_NONACTIONABLE]` | NO_TOOL_CALL | EMPTY_PLAN |
 * | `ticksByOutcome[LLM_SILENT_ALL_MOVING]` | NO_TOOL_CALL | EMPTY_PLAN |
 * | `ticksByOutcome[TIMEOUT_NOOP]` | by its cause | by its cause |
 * | `ticksByOutcome[LLM_EXCEPTION]` | EXCEPTION | EXCEPTION |
 * | `ticksByOutcome[LLM_ABANDONED]` | not silent | not silent |
 * | `ticksByOutcome[RULE_FALLBACK]` | not silent | not silent |
 * | `ticksByOutcome[TIMEOUT_WITH_EMERGENCY]` | not silent | not silent |
 * | `timeoutNoOpByCause[DEADLINE_MISS]` | TIMEOUT | TIMEOUT |
 * | `timeoutNoOpByCause[UNREPAIRABLE_OUTPUT]` | PARSE_ERROR | EMPTY_PLAN |
 * | `timeoutNoOpByCause[EMPTY_UNPARSEABLE]` | PARSE_ERROR | EMPTY_PLAN |
 * | `timeoutNoOpByCause[THINKING_TRUNCATED]` | THINKING_TRUNCATED | THINKING_TRUNCATED |
 * | `timeoutNoOpByCause[CIRCUIT_OPEN]` | BREAKER_OPEN | BREAKER_OPEN |
 * | `timeoutNoOpByCause[NO_TOOL_CALL]` | NO_TOOL_CALL | (no key) |
 * | `timeoutNoOpByCause[TRANSPORT]` | TRANSPORT | (no key) |
 * | `timeoutNoOpByCause[ITERATIONS_EXHAUSTED]` | ITERATIONS_EXHAUSTED | (no key) |
 *
 * Why the old files cannot be split: until #1635 `EMPTY_UNPARSEABLE` held the well-formed silent answer of
 * #1413 (ending 3) and the unparseable answer together, so a file of schema 41 or earlier keeps its
 * `EMPTY_PLAN` count as written; [countsFrom] with that schema reproduces it. `LLM_SILENT_NONACTIONABLE` has no
 * producer since #1413; from schema 42 on it would count under [NO_TOOL_CALL], a silent answer with no tool call.
 *
 * Which exception goes where is decided by `InferenceFailureClassifier`; the adapter then reports the cause on
 * a [TickOutcome.TIMEOUT_NOOP] tick, or on [TickOutcome.LLM_EXCEPTION] for the catch-all.
 *
 * @property sinceSchema The run JSON schema that introduced this cause's `silentCyclesByCause` key.
 * @property lastSchema The last run JSON schema that carries this cause's key; `null` while it is written.
 * @since Issue #1476 (Goal 9B SP5.3)
 */
enum class SilentCycleCause(
	val sinceSchema: Int,
	val lastSchema: Int? = null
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
	 * An empty plan, the cause of files of schema 17-41 only: [TimeoutNoOpCause.EMPTY_UNPARSEABLE] and
	 * [TimeoutNoOpCause.UNREPAIRABLE_OUTPUT], and the outcomes [TickOutcome.LLM_SILENT_ALL_MOVING] and
	 * [TickOutcome.LLM_SILENT_NONACTIONABLE]. Split by Issue #1635 into [NO_TOOL_CALL] and [PARSE_ERROR]; not
	 * written from schema 42 on, still read from older files.
	 */
	EMPTY_PLAN(
		DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE,
		lastSchema = DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES - 1
	),

	/** An LLM `no_op` cycle, [TickOutcome.LLM_NO_OP]. */
	NO_OP(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE),

	/**
	 * [TickOutcome.LLM_EXCEPTION]: the LLM path threw (after its one retry), or the agent could not be created
	 * (Issue #1413), by an exception no other cause names. The catch-all; since Issue #1635 a transport failure,
	 * an unparseable reply, an empty reply and exhausted iterations have their own causes.
	 */
	EXCEPTION(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES),

	/**
	 * [TickOutcome.TIMEOUT_NOOP] with [TimeoutNoOpCause.CIRCUIT_OPEN]: the circuit breaker was open and the LLM
	 * was not called (Issue #1413).
	 */
	BREAKER_OPEN(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES),

	/**
	 * The model finished its answer without a tool call (Issue #1635): [TimeoutNoOpCause.NO_TOOL_CALL] (a
	 * well-formed silent answer on a busy station, or a reply with neither text nor a tool call) and the outcome
	 * [TickOutcome.LLM_SILENT_ALL_MOVING], whose own `ticksByOutcome` key keeps it apart.
	 */
	NO_TOOL_CALL(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES),

	/**
	 * The model's reply could not be parsed (Issue #1635): [TimeoutNoOpCause.EMPTY_UNPARSEABLE] and
	 * [TimeoutNoOpCause.UNREPAIRABLE_OUTPUT], for example tool-call arguments that are no JSON object, or
	 * Ollama's own refusal to parse a tool call.
	 */
	PARSE_ERROR(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES),

	/**
	 * The transport to Ollama failed (Issue #1635): [TimeoutNoOpCause.TRANSPORT] — a refused or reset
	 * connection, an HTTP error status, a broken or unreadable response stream — in an inference, at agent
	 * creation or at warm-up. Carved out of [EXCEPTION].
	 */
	TRANSPORT(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES),

	/**
	 * The agent's tool loop hit `maxAgentIterations` (Koog's `AIAgentMaxNumberOfIterationsReachedException`,
	 * Issue #1635): [TimeoutNoOpCause.ITERATIONS_EXHAUSTED]. Carved out of [EXCEPTION].
	 */
	ITERATIONS_EXHAUSTED(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES);

	/** Whether a file of [schemaVersion] carries this cause's `silentCyclesByCause` key. */
	fun isCarriedAt(schemaVersion: Int): Boolean =
		sinceSchema <= schemaVersion && (lastSchema == null || schemaVersion <= lastSchema)

	companion object {
		/**
		 * The causes by which an inference can fail after a partial emission (Issue #1714), in declaration order: the
		 * keys of [DispatcherRunSnapshot.cyclesFailedAfterEmissionByCause]. A no-op, an answer without a failure and
		 * a breaker skip end no such cycle.
		 */
		val FAILED_AFTER_EMISSION: List<SilentCycleCause> =
			listOf(TIMEOUT, THINKING_TRUNCATED, EXCEPTION, NO_TOOL_CALL, PARSE_ERROR, TRANSPORT, ITERATIONS_EXHAUSTED)

		/**
		 * The failures that say the server is overloaded or unreachable, the only ones that feed [LlmCircuitBreaker]
		 * from an inference (Issue #1714, F1 of the #1630 findings ruling, after #1635 decision 5): a missed deadline
		 * with or without a partial emission, a transport failure and the catch-all exception. A cycle that ended by
		 * [ITERATIONS_EXHAUSTED], [PARSE_ERROR] or [NO_TOOL_CALL] got its answers from the server and records a
		 * success; [THINKING_TRUNCATED] keeps its own rule of #1342 (a failure).
		 */
		val SERVER_FAILURES: Set<SilentCycleCause> = setOf(TIMEOUT, TRANSPORT, EXCEPTION)

		/** The causes a file of [schemaVersion] carries, in declaration order. */
		fun carriedAt(schemaVersion: Int): List<SilentCycleCause> = entries.filter { it.isCarriedAt(schemaVersion) }

		/**
		 * The cause a [TickOutcome] key counts under, by the table above; `null` when the outcome is not silent
		 * or (for [TickOutcome.TIMEOUT_NOOP]) when its [TimeoutNoOpCause] decides.
		 */
		fun ofOutcome(
			outcome: TickOutcome,
			schemaVersion: Int = DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION
		): SilentCycleCause? =
			when (outcome) {
				TickOutcome.LLM_NO_OP -> {
					NO_OP
				}

				TickOutcome.LLM_SILENT_NONACTIONABLE, TickOutcome.LLM_SILENT_ALL_MOVING -> {
					if (isSplit(schemaVersion)) NO_TOOL_CALL else EMPTY_PLAN
				}

				TickOutcome.LLM_EXCEPTION -> {
					EXCEPTION
				}

				TickOutcome.TIMEOUT_NOOP,
				TickOutcome.LLM_ACTIONS, TickOutcome.LLM_REPAIRED, TickOutcome.LLM_ABANDONED,
				TickOutcome.RULE_FALLBACK, TickOutcome.TIMEOUT_WITH_EMERGENCY
				-> {
					null
				}
			}

		/** The cause a [TimeoutNoOpCause] key counts under, by the table above; every key has one. */
		fun ofTimeoutNoOpCause(
			cause: TimeoutNoOpCause,
			schemaVersion: Int = DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION
		): SilentCycleCause =
			when (cause) {
				TimeoutNoOpCause.DEADLINE_MISS -> {
					TIMEOUT
				}

				TimeoutNoOpCause.UNREPAIRABLE_OUTPUT, TimeoutNoOpCause.EMPTY_UNPARSEABLE -> {
					if (isSplit(schemaVersion)) PARSE_ERROR else EMPTY_PLAN
				}

				TimeoutNoOpCause.THINKING_TRUNCATED -> {
					THINKING_TRUNCATED
				}

				TimeoutNoOpCause.CIRCUIT_OPEN -> {
					BREAKER_OPEN
				}

				TimeoutNoOpCause.NO_TOOL_CALL -> {
					NO_TOOL_CALL
				}

				TimeoutNoOpCause.TRANSPORT -> {
					TRANSPORT
				}

				TimeoutNoOpCause.ITERATIONS_EXHAUSTED -> {
					ITERATIONS_EXHAUSTED
				}
			}

		/** The cause of one cycle, or `null` when it was not silent. */
		fun of(
			outcome: TickOutcome,
			timeoutNoOpCause: TimeoutNoOpCause?
		): SilentCycleCause? = timeoutNoOpCause?.let { ofTimeoutNoOpCause(it) } ?: ofOutcome(outcome)

		/** Whether a cycle with [outcome] gave no command: a silent cycle, counted under one cause. */
		fun isSilent(outcome: TickOutcome): Boolean = outcome == TickOutcome.TIMEOUT_NOOP || ofOutcome(outcome) != null

		private fun isSplit(schemaVersion: Int): Boolean =
			schemaVersion >= DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES

		/**
		 * The silent cycles of a run by cause, from its two string-keyed tick maps, by the table above for
		 * [schemaVersion]: every cause that schema carries is present ([carriedAt]), and only those. An unknown key
		 * is ignored.
		 */
		fun countsFrom(
			ticksByOutcome: Map<String, Long>,
			timeoutNoOpByCause: Map<String, Long>,
			schemaVersion: Int = DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION
		): Map<String, Long> {
			val counts = carriedAt(schemaVersion).associateTo(LinkedHashMap()) { it.name to 0L }

			fun add(
				cause: SilentCycleCause?,
				count: Long
			) {
				// A cause the schema does not carry (an LLM exception before schema 41 was no silent cycle) adds nothing.
				if (cause != null && cause.name in counts) counts[cause.name] = counts.getValue(cause.name) + count
			}
			ticksByOutcome.forEach { (name, count) ->
				TickOutcome.entries.firstOrNull { it.name == name }?.let { add(ofOutcome(it, schemaVersion), count) }
			}
			timeoutNoOpByCause.forEach { (name, count) ->
				TimeoutNoOpCause.entries.firstOrNull { it.name == name }?.let {
					add(ofTimeoutNoOpCause(it, schemaVersion), count)
				}
			}
			return counts
		}
	}
}
