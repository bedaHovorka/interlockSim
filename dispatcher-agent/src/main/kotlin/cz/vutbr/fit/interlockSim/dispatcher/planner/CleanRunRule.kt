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

import cz.vutbr.fit.interlockSim.command.ActionAuthor

/**
 * The clean-run rule of Goal 9B (Issue #1476; rulings Q1 and Q2 of #1475), word for word:
 *
 * > A run is clean when its end cause is natural completion, its run JSON has the #1476 schema or later,
 * > every author other than `LLM` and `TIMEOUT_NOOP` has zero actions, and the unattributed-action count
 * > of #1477 is zero. A silent cycle (`TIMEOUT_NOOP`, an LLM `no_op`, an empty plan) is not a counted
 * > action and does not break a clean run; silent cycles are counted by cause. Whatever a silence lets
 * > happen is still counted (an expiry is `EXPIRY`). An action with no author goes to the
 * > unattributed-action counter, never to a new `ActionAuthor` value. Scripted test commands carry author
 * > `LLM`; the run-level command-source field of the #1476 schema tells a scripted run from an LLM run.
 *
 * Read from the run JSON alone: [DispatcherRunSnapshot.endCause], [DispatcherRunSnapshot.schemaVersion],
 * [DispatcherRunSnapshot.actionsByAuthor] (which holds the counted automatics, [CountedAutomatic]) and
 * [DispatcherRunSnapshot.unattributedApplies] (the unattributed-action counter #1477 fills). An absent
 * counter means not clean: a file before the #1476 schema, or a snapshot of that schema whose
 * [DispatcherRunSnapshot.countedAutomatics] is absent (a `TIMEOUT_ABORT` or `CRASH` snapshot, which also
 * fails the end cause), [Violation.SCHEMA_BEFORE_CLEAN_RUN_RULE]. A missing key is absent too: a snapshot of
 * the #1476 schema or later that lacks a key its schema carries -- a [CountedAutomatic] row, an
 * [ActionAuthor] key of [DispatcherRunSnapshot.actionsByAuthor] or a [SilentCycleCause] key -- or whose
 * author total is below the sum of that author's rows is [Violation.INCOMPLETE_COUNTERS]. The keys a file
 * must carry are pinned to the schema that introduced them ([CountedAutomatic.sinceSchema],
 * [AUTHOR_SINCE_SCHEMA], [SilentCycleCause.sinceSchema] and [SilentCycleCause.lastSchema]), so a file of the #1476
 * schema stays judgeable after a later schema adds or retires a key.
 *
 * ## Scope: the rule judges LLM and scripted runs
 *
 * The rule applies to runs whose [DispatcherRunSnapshot.commandSource] is [CommandSourceKind.LLM] or
 * [CommandSourceKind.SCRIPTED]. This is the scope of the rule, not a sixth clause of it: row C15 of
 * #1475 rules that the rule-based control arm is "judged by `ExitPassBars` and #895, not by the clean
 * rule", and ADR part 1 §3.4 counts only `kind = LLM` in LLM campaigns. A run outside that scope
 * ([CommandSourceKind.RULE_BASED], [CommandSourceKind.NONE], or a #1476-schema file with no source) is
 * never judged clean, [Violation.NO_COMMAND_SOURCE]: a run with zero dispatcher actions has no evidence
 * about its authors, so leaving it out fails closed. The JVM `sim` mode's run JSON (Issue #1625, owner ruling R39)
 * has the source [CommandSourceKind.NONE], so the rule judges no `sim` run. The in-run FATAL count of schema 50
 * is no clause of the rule either.
 *
 * ## Decided here: open point O3 of #1475
 *
 * - The counter key names of C1-C15: [CountedAutomatic] for the rows without an action path, the
 *   [cz.vutbr.fit.interlockSim.command.ActionAuthor] names for the rest.
 * - Whether `LLM_EXCEPTION` and the open-breaker skip become silent-cycle causes: **decided in #1413**
 *   (traffic-simulation-expert ruling, option A). #1413 removed the rule fallback from the LLM runtime, so
 *   both are silent cycles now, each under its own cause: [SilentCycleCause.EXCEPTION] (from
 *   `ticksByOutcome[LLM_EXCEPTION]`, which also holds an agent-creation failure) and
 *   [SilentCycleCause.BREAKER_OPEN] (from `timeoutNoOpByCause[CIRCUIT_OPEN]`). Both keys are required from
 *   schema 41 on ([SilentCycleCause.sinceSchema]), so an older file stays judgeable.
 * - The SP11 causes (Issue #1635, decision 6 of that ruling): `EMPTY_PLAN` is split into
 *   [SilentCycleCause.NO_TOOL_CALL] and [SilentCycleCause.PARSE_ERROR], and [SilentCycleCause.TRANSPORT] and
 *   [SilentCycleCause.ITERATIONS_EXHAUSTED] are carved out of [SilentCycleCause.EXCEPTION], which stays the
 *   catch-all. The four keys are required from schema 42 on; `EMPTY_PLAN` only up to schema 41
 *   ([SilentCycleCause.lastSchema]). The causes of a run are, in full: `TIMEOUT`, `THINKING_TRUNCATED`,
 *   `NO_OP`, `EXCEPTION`, `BREAKER_OPEN`, `NO_TOOL_CALL`, `PARSE_ERROR`, `TRANSPORT`, `ITERATIONS_EXHAUSTED`
 *   (and `EMPTY_PLAN` in files up to schema 41); every one is a silent cycle and none breaks a clean run. The
 *   mapping from the tick keys is the table of [SilentCycleCause].
 * - The cycle-outcome key of a timed-out cycle that already posted an emergency command (ADR part 1 §3.2):
 *   `TIMEOUT_WITH_EMERGENCY` in [DispatcherRunSnapshot.ticksByOutcome], never `TIMEOUT_NOOP` with
 *   `DEADLINE_MISS` and never a [SilentCycleCause]; its emergency commands count under `LLM`. The table
 *   below names its writer. The #1475 test that such a cycle is not silent lands with that producer.
 * - Authors with an action path (C8-C12, C15) count every action they originate, refused or applied; the
 *   once-per-state-change rule of #1475 §1b.1 applies to the automatics only.
 *
 * ## Keys spelled here, written by later leaves
 *
 * The #1474 ADR assigns the spelling of these keys to #1476. Each leaf adds its key with its producer and
 * bumps the schema; none exists before then.
 *
 * | Key | Meaning | Writer |
 * |---|---|---|
 * | `cyclesPartial`, `cyclesRefused`, `cyclesStale`, `cyclesUndrained`, `cyclesTimedOut` | cycle counters | #1482 |
 * | `drainLagDnDistribution`, `drainLagDoDistribution` | D−N and D−O (undrained left out of D−N) | #1482 |
 * | `staleRefusalsByAuthor` | `staleRefusals` by author (the total is #1463's) | #1481 (schema 21); `OPERATOR` #1619 (a SEMI_AUTO row refused stale) |
 * | `translationRefusalsByCode`, `translationRefusalsByAuthor` | refusals at translation (N) | #1572 (schema 23) |
 * | `pacingRateDistribution`, `secondsAtMinimumSpeed` | recomputes (at most one per control step) per applied paced rate (two decimals, summed per key); **simulated** seconds at the paced minimum; `null` without pacing | #1618 (schema 49) |
 * | `emergencyLatencyBreaches` | R9 latency breaches | #1484 |
 * | `operatorRejected` | SEMI_AUTO rows the operator rejected; > 0 is not clean ([Violation.OPERATOR_REJECTED]), required from schema 52 ([DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_REJECTED]) | #1619 (schema 52) |
 * | `TIMEOUT_WITH_EMERGENCY` (a `ticksByOutcome` key) | a timed-out cycle that posted an emergency command | #1484 |
 * | `seq`, `cycleId`, `observedAt`, `snapshotAt`, `drainedAt` | seq, cycle id, O, N, D (own schema number) | #1482 |
 *
 * O4 of #1475, the end cause of the live-conflict auto-pause, is resolved by #1485: it has no end cause of its
 * own, because no run ends by the auto-pause (a headless pause is a no-op, a GUI operator resumes or stops the
 * run, and the conflict stays recorded in `RailwayOutcome.conflicts`; #1485 ruling R6).
 * When a C10 or C11 producer is added, its leaf adds its own [CountedAutomatic] row with a schema bump.
 *
 * `c7Clean` stays as it was (no `RULE_FALLBACK` and no `SAFETY_NET` action) and is still written, for old readers and
 * the report table, but it is deprecated: since Issue #1619 (SP6) the run and arm gate of [RunReportAggregator]
 * judges a run in this rule's scope by this rule ([RunReportAggregator.cleanTermPassed]); a run outside the scope
 * keeps the `c7Clean` term, so a control arm's verdict does not move.
 *
 * @since Issue #1476 (Goal 9B SP5.3)
 */
object CleanRunRule {
	/** The authors whose actions a clean run may hold. */
	val ALLOWED_AUTHORS: Set<ActionAuthor> = setOf(ActionAuthor.LLM, ActionAuthor.TIMEOUT_NOOP)

	/**
	 * The command sources this rule judges; a run of another source, or with no recorded source, is out of its
	 * scope ([Violation.NO_COMMAND_SOURCE]). [RunReportAggregator] reads the same set to choose a run's clean term.
	 */
	val SCOPE: Set<CommandSourceKind> = setOf(CommandSourceKind.LLM, CommandSourceKind.SCRIPTED)

	/** Why a run is not clean; [violations] lists every one that applies. */
	enum class Violation {
		/** The end cause is not natural completion (or the snapshot is in progress). */
		NOT_NATURAL_COMPLETION,

		/** The run JSON predates the #1476 schema: its counters are absent. */
		SCHEMA_BEFORE_CLEAN_RUN_RULE,

		/**
		 * A snapshot of the #1476 schema or later lacks a counter key its schema carries, or an author total
		 * is below the sum of its counted rows: an incomplete record, never clean.
		 */
		INCOMPLETE_COUNTERS,

		/** An author other than `LLM` and `TIMEOUT_NOOP` acted, a counted automatic included. */
		COUNTED_AUTHOR_ACTED,

		/** At least one applied action had no author (the unattributed-action counter is not zero). */
		UNATTRIBUTED_ACTIONS,

		/** Out of the rule's scope: the run's command source is not LLM or scripted, or is absent. */
		NO_COMMAND_SOURCE,

		/**
		 * The operator rejected at least one SEMI_AUTO row (Issue #1619; ADR §2.1): not a denial and not an action,
		 * but a run the operator steered is not autonomous.
		 */
		OPERATOR_REJECTED
	}

	/** The #1476 schema, the floor of [AUTHOR_SINCE_SCHEMA]. */
	private const val SCHEMA_OF_1476: Int = DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE

	/**
	 * The run JSON schema from which each author's `actionsByAuthor` key is required (Issue #1476), written
	 * out by hand. The floor is the #1476 schema, since an older file is refused whatever it carries. A leaf
	 * that adds an [ActionAuthor] value must add its entry here with the schema it bumps to, so a file of an
	 * older schema is not required to carry the new key; `CleanRunRuleTest` fails while an author has no entry.
	 */
	internal val AUTHOR_SINCE_SCHEMA: Map<ActionAuthor, Int> =
		mapOf(
			ActionAuthor.LLM to SCHEMA_OF_1476,
			ActionAuthor.OPERATOR to SCHEMA_OF_1476,
			ActionAuthor.RULE_BASED to SCHEMA_OF_1476,
			ActionAuthor.EXPIRY to SCHEMA_OF_1476,
			ActionAuthor.ORPHAN_SWEEP to SCHEMA_OF_1476,
			ActionAuthor.EMERGENCY_SYSTEM to SCHEMA_OF_1476,
			ActionAuthor.WATCHDOG to SCHEMA_OF_1476,
			ActionAuthor.SAFETY_NET to SCHEMA_OF_1476,
			ActionAuthor.RULE_FALLBACK to SCHEMA_OF_1476,
			ActionAuthor.TIMEOUT_NOOP to SCHEMA_OF_1476
		)

	/** The [CountedAutomatic] keys a file of [schemaVersion] must carry in `countedAutomatics`. */
	internal fun requiredCountedAutomaticKeys(schemaVersion: Int): Set<String> =
		CountedAutomatic.entries
			.filter { it.sinceSchema <= schemaVersion }
			.mapTo(mutableSetOf()) { it.name }

	/** The [ActionAuthor] keys a file of [schemaVersion] must carry in `actionsByAuthor`. */
	internal fun requiredAuthorKeys(schemaVersion: Int): Set<String> =
		AUTHOR_SINCE_SCHEMA
			.filterValues { it <= schemaVersion }
			.keys
			.mapTo(mutableSetOf()) { it.name }

	/**
	 * The [SilentCycleCause] keys a file of [schemaVersion] must carry in `silentCyclesByCause`, each from its
	 * [SilentCycleCause.sinceSchema] up to its [SilentCycleCause.lastSchema] (Issues #1413 and #1635): a schema-40
	 * file without `EXCEPTION` and `BREAKER_OPEN` is still judged, a schema-41 file without them is incomplete; a
	 * schema-41 file without the SP11 causes is still judged, a schema-42 file without them is incomplete, and a
	 * schema-42 file needs no `EMPTY_PLAN`.
	 */
	internal fun requiredSilentCycleCauseKeys(schemaVersion: Int): Set<String> =
		SilentCycleCause.carriedAt(schemaVersion).mapTo(mutableSetOf()) { it.name }

	/**
	 * Whether [snapshot], a file of the #1476 schema or later with a `countedAutomatics` map, lacks a key its
	 * schema carries or holds an author total below the sum of that author's rows.
	 */
	private fun incomplete(
		snapshot: DispatcherRunSnapshot,
		counted: Map<String, Long>
	): Boolean {
		val schema = snapshot.schemaVersion
		val silent = snapshot.silentCyclesByCause
		val missingKey =
			!counted.keys.containsAll(requiredCountedAutomaticKeys(schema)) ||
				!snapshot.actionsByAuthor.keys.containsAll(requiredAuthorKeys(schema)) ||
				silent == null ||
				!silent.keys.containsAll(requiredSilentCycleCauseKeys(schema)) ||
				(schema >= DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_REJECTED && snapshot.operatorRejected == null)
		val authorBelowRows =
			CountedAutomatic.entries
				.groupBy { it.author.name }
				.any { (author, rows) ->
					(snapshot.actionsByAuthor[author] ?: 0L) < rows.sumOf { counted[it.name] ?: 0L }
				}
		return missingKey || authorBelowRows
	}

	/**
	 * The schema condition [snapshot] fails: [Violation.SCHEMA_BEFORE_CLEAN_RUN_RULE] for a file before the rule's
	 * schema or without a `countedAutomatics` map, else [Violation.INCOMPLETE_COUNTERS] when [incomplete]; `null`
	 * when it passes.
	 */
	private fun schemaViolation(snapshot: DispatcherRunSnapshot): Violation? {
		val counted = snapshot.countedAutomatics
		return when {
			snapshot.schemaVersion < DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE || counted == null -> {
				Violation.SCHEMA_BEFORE_CLEAN_RUN_RULE
			}

			incomplete(snapshot, counted) -> {
				Violation.INCOMPLETE_COUNTERS
			}

			else -> {
				null
			}
		}
	}

	/** Whether [snapshot] is a clean run. */
	fun isClean(snapshot: DispatcherRunSnapshot): Boolean = violations(snapshot).isEmpty()

	/** Every condition of the rule [snapshot] fails, in the order of [Violation]; empty for a clean run. */
	fun violations(snapshot: DispatcherRunSnapshot): List<Violation> =
		buildList {
			if (snapshot.endCause != RunEndCause.NATURAL_COMPLETION) add(Violation.NOT_NATURAL_COMPLETION)
			schemaViolation(snapshot)?.let(::add)
			val counted = snapshot.actionsByAuthor.filterKeys { it !in ALLOWED_AUTHORS.map(ActionAuthor::name) }
			if (counted.values.any { it != 0L }) add(Violation.COUNTED_AUTHOR_ACTED)
			if (snapshot.unattributedApplies != 0L) add(Violation.UNATTRIBUTED_ACTIONS)
			// Scope, not a clause (see the KDoc): a file before the #1476 schema has no source and is
			// already refused above, so the absent source is a violation only from that schema on.
			val inScope = snapshot.commandSource?.kind in SCOPE
			val sourceExpected = snapshot.schemaVersion >= DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE
			if (!inScope && (snapshot.commandSource != null || sourceExpected)) add(Violation.NO_COMMAND_SOURCE)
			if ((snapshot.operatorRejected ?: 0L) > 0L) add(Violation.OPERATOR_REJECTED)
		}
}
