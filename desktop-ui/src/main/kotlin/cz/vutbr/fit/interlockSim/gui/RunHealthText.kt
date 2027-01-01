/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import kotlin.math.ceil

/**
 * The run-health lines of the KPI dashboard (Issue #1622, Goal 9B SP10.7), computed from the frozen run snapshot and
 * the run's one end cause -- pure formatting, no Swing.
 *
 * Every line fills at run end only (ruling F2): while the run goes nothing here is published, so [RUNNING] shows
 * dashes and no failure line. The end cause is the value the STOPPED transition persisted (`Persisted.endCause`,
 * through `RunEndCause`), never `SimulationRunner.isRunning()` plus a failure field.
 *
 * @property run "Run clean", "Run not clean: n expiries, m sweeps", or "Run: –" (no dispatcher, or a run out of
 *   [CleanRunRule]'s scope)
 * @property runDetail the tooltip of [run]: every [CleanRunRule.Violation] and every author outside
 *   [CleanRunRule.ALLOWED_AUTHORS] that acted; `null` for a clean run or a dash
 * @property failure "Failed: ..." for an end cause that is a failure; empty while running and for a natural
 *   completion or a manual stop
 * @property p95Dn the p95 of D − N; "–" for a run without the routing thread
 * @property p95Do the p95 of D − O; "–" likewise
 * @property staleRefusals the `STALE_SNAPSHOT` refusals by every author; "–" likewise
 * @property commitRefusals the commit-stage refusals by every code; "–" likewise
 * @property reason the one sentence of a failed run ([RunFailureSentence], Issue #1957), shown instead of [failure];
 *   `null` for a run that did not fail or that has no more to say than [failure]
 * @since Issue #1622 (Goal 9B SP10.7)
 */
internal data class RunHealthText(
	val run: String,
	val runDetail: String?,
	val failure: String,
	val p95Dn: String,
	val p95Do: String,
	val staleRefusals: String,
	val commitRefusals: String,
	val reason: String? = null
) {
	/** @since Issue #1622 (Goal 9B SP10.7) */
	companion object {
		private const val NONE = "–"
		private const val P95 = 0.95

		/** The rows of the expiry, counted in "n expiries". */
		private val EXPIRY_ROWS =
			setOf(
				CountedAutomatic.EXPIRY_WHOLE_HOLDING,
				CountedAutomatic.EXPIRY_OCCUPYING_TAIL,
				CountedAutomatic.EXPIRY_ON_REQUEST
			)

		/** The rows of the orphan sweeper, counted in "m sweeps". */
		private val SWEEP_ROWS =
			setOf(CountedAutomatic.SWEEP_STALE, CountedAutomatic.SWEEP_PARTIAL, CountedAutomatic.SWEEP_PHANTOM)

		/** The causes with a line of their own; every other failure shows its enum name. */
		private val FAILURE_LINES: Map<RunEndCause, String> =
			mapOf(
				RunEndCause.DISPATCHER_IDLE to "Failed: dispatcher idle",
				RunEndCause.ENGINE_STALLED to "Failed: engine stalled (watchdog)",
				RunEndCause.DISPATCHER_FAILURE_BOUND to "Failed: dispatcher failure bound"
			)

		/** The two ends that are no failure. */
		private val GOOD_ENDS = setOf(RunEndCause.NATURAL_COMPLETION, RunEndCause.MANUAL_STOP)

		/** The lines while the run goes, and before any run: dashes, no failure line. */
		val RUNNING: RunHealthText =
			RunHealthText(
				run = "Run: $NONE",
				runDetail = null,
				failure = "",
				p95Dn = "p95 D−N: $NONE",
				p95Do = "p95 D−O: $NONE",
				staleRefusals = "Stale refusals: $NONE",
				commitRefusals = "Commit refusals: $NONE"
			)

		/**
		 * The lines of an ended run: [snapshot] is the run's frozen snapshot (`null` for a run with no dispatcher),
		 * [endCause] the cause the run end recorded (`null` when none was recorded), [observed] the counted acts the
		 * Warnings tab saw per row, a lower bound of the expiry and sweep figures (a manual stop whose run-end hand-off
		 * timed out freezes no expiry count).
		 */
		fun of(
			snapshot: DispatcherRunSnapshot?,
			endCause: RunEndCause?,
			observed: Map<CountedAutomatic, Long> = emptyMap(),
			failure: SimulationException? = null,
			stopTime: Double? = null
		): RunHealthText {
			val (run, detail) = runLine(snapshot, observed)
			return RunHealthText(
				run = run,
				runDetail = detail,
				failure = failureLine(endCause ?: snapshot?.endCause),
				p95Dn = "p95 D−N: ${ticks(p95(snapshot?.drainLagDnDistribution))}",
				p95Do = "p95 D−O: ${ticks(p95(snapshot?.drainLagDoDistribution))}",
				staleRefusals = "Stale refusals: ${snapshot?.staleRefusalsByAuthor?.values?.sum() ?: NONE}",
				commitRefusals = "Commit refusals: ${snapshot?.commitRefusalsByCode?.values?.sum() ?: NONE}",
				reason = reason(endCause ?: snapshot?.endCause, failure, stopTime)
			)
		}

		/**
		 * The nearest-rank 95th percentile of a histogram of control steps (decimal-string keys to counts): the
		 * smallest step whose cumulative count reaches `ceil(0.95 * total)`. `null` for an absent or empty one.
		 */
		fun p95(distribution: Map<String, Long>?): Long? {
			val steps =
				distribution
					?.mapKeys { it.key.toLong() }
					?.filterValues { it > 0L }
					?.toSortedMap()
					?.takeIf { it.isNotEmpty() } ?: return null
			val rank = ceil(P95 * steps.values.sum()).toLong()
			var seen = 0L
			for ((step, count) in steps) {
				seen += count
				if (seen >= rank) return step
			}
			return steps.lastKey()
		}

		/** No reason for a run that did not fail. */
		private fun reason(
			cause: RunEndCause?,
			failure: SimulationException?,
			stopTime: Double?
		): String? {
			if (cause == null || cause in GOOD_ENDS || failure == null) return null
			return RunFailureSentence.of(failure, stopTime)
		}

		private fun ticks(value: Long?): String = value?.let { "$it ticks" } ?: NONE

		private fun failureLine(cause: RunEndCause?): String =
			when (cause) {
				null, in GOOD_ENDS -> ""
				else -> FAILURE_LINES[cause] ?: "Failed: ${cause.name}"
			}

		/** The run line and its tooltip. */
		private fun runLine(
			snapshot: DispatcherRunSnapshot?,
			observed: Map<CountedAutomatic, Long>
		): Pair<String, String?> {
			if (snapshot == null) return "Run: $NONE" to null
			val violations = CleanRunRule.violations(snapshot)
			// Ruling F4: a dash for a run out of the rule's scope, whatever else it violates -- a rule-based run also
			// counts its RULE_BASED actions, so "only NO_COMMAND_SOURCE" would never hold for one.
			if (CleanRunRule.Violation.NO_COMMAND_SOURCE in violations) return "Run: $NONE" to null
			if (violations.isEmpty()) return "Run clean" to null
			val counted = snapshot.countedAutomatics.orEmpty()
			val count = { row: CountedAutomatic -> maxOf(counted.getOrElse(row.name) { 0L }, observed[row] ?: 0L) }
			val expiries = EXPIRY_ROWS.sumOf(count)
			val sweeps = SWEEP_ROWS.sumOf(count)
			val allowed = CleanRunRule.ALLOWED_AUTHORS.map(ActionAuthor::name).toSet()
			val authors =
				snapshot.actionsByAuthor
					.filter { (author, count) -> author !in allowed && count != 0L }
					.map { (author, count) -> "$author $count" }
			val detail = (violations.map { it.name } + authors).joinToString(", ")
			return "Run not clean: $expiries expiries, $sweeps sweeps" to detail
		}
	}
}
