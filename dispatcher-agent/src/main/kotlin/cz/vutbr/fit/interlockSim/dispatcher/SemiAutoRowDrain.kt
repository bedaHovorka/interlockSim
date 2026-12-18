/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.SemiAutoRow
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingRun
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import java.util.IdentityHashMap

/**
 * The simulation thread's side of the SEMI_AUTO rows of one [DispatchDecisionApplier] (Issue #1619; ADR part 1 §4):
 * what the applier does at each drain D with the rows [holder] hands over. Simulation thread only.
 *
 * - **Routed arm (ruling F1).** The routing thread held the row; at D an approved row (or one past K) is re-keyed in
 *   the run's ledger to its `OPERATOR` commands and parent, and posted to the run's low-level queue just before that
 *   drain, so it commits at the first drain after approval, or is refused `STALE_SNAPSHOT` there with author
 *   `OPERATOR` through the existing refusal reporting. [noteCommit] and [settleRouted] give each row its outcome.
 * - **Inline arm (ruling F2).** The applier held the row at O = N = D ([holdInline]); at D an approved row within K
 *   is carried out through the applier's per-decision path with its held batch, and a row past K is refused stale.
 * - **Reject (ruling F4).** The row's ledger entries are taken and forgotten, one [OperatorRejection] per parent goes
 *   to [rejectionSink], and nothing else is published: no refusal, no action outcome, no stamp.
 *
 * @since Issue #1619 (Goal 9B SP6.5)
 */
internal class SemiAutoRowDrain(
	private val holder: SemiAutoRowHolder,
	private val rejectionSink: OperatorRejectionSink?
) {
	/** A decision held as a row by an inline arm, with its correlation. */
	class InlineRow(
		val decision: DispatchDecision,
		val correlation: CommandCorrelationMap.CommandAndTick?
	) {
		/** The correlation the row commits with: author `OPERATOR` (#1475 C12). */
		fun operatorCorrelation(tick: Long): CommandCorrelationMap.CommandAndTick =
			correlation?.copy(author = ActionAuthor.OPERATOR)
				?: CommandCorrelationMap.CommandAndTick(CommandId(-1L), tick, ActionAuthor.OPERATOR)
	}

	/** What the applier does with a due inline row. */
	interface InlineActions {
		/** Carries out [row] with its held [batch] and [correlation]; the denial of its outcome, `null` on success. */
		fun commitHeld(
			row: InlineRow,
			batch: LowLevelBatch,
			correlation: CommandCorrelationMap.CommandAndTick
		): Denial?

		/** Reports [row] refused [denial] (`STALE_SNAPSHOT`) with [correlation]. */
		fun reportStale(
			row: InlineRow,
			correlation: CommandCorrelationMap.CommandAndTick,
			denial: Denial.Stale
		)
	}

	private val inlineRows = HashMap<Long, InlineRow>()
	private val rowOfCommand = IdentityHashMap<LowLevelCommand, Long>()
	private val routedResults = LinkedHashMap<Long, PostedRow>()

	/** A posted routed row: how many commands it posted and what came of each one noted so far. */
	private class PostedRow(
		val commands: Int
	) {
		val results = mutableListOf<CommitResult>()
	}

	/** Holds [decision] translated to [batch] as an inline row described by [summary]. */
	fun holdInline(
		decision: DispatchDecision,
		correlation: CommandCorrelationMap.CommandAndTick?,
		batch: LowLevelBatch,
		summary: String
	) {
		val row = holder.hold(batch, summary)
		inlineRows[row.id] = InlineRow(decision, correlation)
	}

	/**
	 * The rows due at drain [tick]: rejected ones are recorded, inline ones are carried out or refused through
	 * [inline], routed ones are posted to [run]'s queue for its drain at this tick; when [run] is `null` (a closed run)
	 * they are settled [SemiAutoRowHolder.OUTCOME_RUN_ENDED], never left posted with no outcome.
	 */
	fun drainAt(
		tick: Long,
		run: RoutingRun?,
		inline: InlineActions
	) {
		val due = holder.takeDue(tick)
		due.rejected.forEach { reject(it, run) }
		for (row in due.toPost) {
			val inlineRow = inlineRows.remove(row.id)
			when {
				inlineRow != null -> commitInline(row, inlineRow, tick, inline)
				run != null -> postRouted(row, run)
				else -> holder.settle(row.id, SemiAutoRowState.RUN_ENDED, SemiAutoRowHolder.OUTCOME_RUN_ENDED)
			}
		}
	}

	private fun commitInline(
		row: SemiAutoRow,
		inlineRow: InlineRow,
		tick: Long,
		inline: InlineActions
	) {
		val correlation = inlineRow.operatorCorrelation(tick)
		val n = row.batch.snapshotTick
		if (tick - n > LowLevelDrain.STALENESS_BOUND_STEPS) {
			inline.reportStale(inlineRow, correlation, LowLevelDrain.staleDenial(n, tick))
			holder.settle(row.id, SemiAutoRowState.STALE, SemiAutoRowHolder.OUTCOME_STALE)
			return
		}
		settle(row.id, inline.commitHeld(inlineRow, row.batch, correlation))
	}

	/** Re-keys [row]'s commands to their `OPERATOR` copies and parent in [run]'s ledger, and posts the row. */
	private fun postRouted(
		row: SemiAutoRow,
		run: RoutingRun
	) {
		val parents = IdentityHashMap<RoutedDecision, RoutedDecision>()
		row.heldBatch.commands.zip(row.batch.commands).forEach { (held, restamped) ->
			rowOfCommand[restamped] = row.id
			val parent = run.ledger.take(held) ?: return@forEach
			val operatorParent =
				parents.getOrPut(parent) {
					run.ledger.forgetParts(parent)
					parent.copy(correlation = parent.correlation.copy(author = ActionAuthor.OPERATOR))
				}
			run.ledger.register(restamped, operatorParent)
		}
		routedResults[row.id] = PostedRow(row.batch.commands.size)
		run.queue.post(row.batch)
	}

	/** Records what came of [commit] when it is a command of a posted row (routed arm). */
	fun noteCommit(commit: CommandCommit) {
		val id = rowOfCommand.remove(commit.command) ?: return
		routedResults[id]?.results?.add(commit.result)
	}

	/**
	 * Settles every routed row this drain took: by its first refusal, or committed when every command of it was
	 * carried out. A row with a command the drain never reported (the executor threw inside the routed drain) is
	 * settled [SemiAutoRowHolder.OUTCOME_NOT_CARRIED], never committed.
	 */
	fun settleRouted() {
		if (routedResults.isEmpty()) return
		routedResults.forEach { (id, posted) ->
			val denial = posted.results.firstNotNullOfOrNull(::denialOf)
			when {
				denial != null -> settle(id, denial)
				posted.results.size < posted.commands ->
					holder.settle(id, SemiAutoRowState.REFUSED, SemiAutoRowHolder.OUTCOME_NOT_CARRIED)
				else -> settle(id, null)
			}
		}
		rowOfCommand.values.removeAll(routedResults.keys)
		routedResults.clear()
	}

	private fun settle(
		id: Long,
		denial: Denial?
	) {
		when {
			denial == null -> holder.settle(id, SemiAutoRowState.COMMITTED, SemiAutoRowHolder.OUTCOME_COMMITTED)
			denial is Denial.Stale -> holder.settle(id, SemiAutoRowState.STALE, SemiAutoRowHolder.OUTCOME_STALE)
			else ->
				holder.settle(id, SemiAutoRowState.REFUSED, SemiAutoRowHolder.refusedOutcome(denial.code.name))
		}
	}

	/** A rejected row (ruling F4): its parents leave the ledger and each goes to [rejectionSink] once. */
	private fun reject(
		row: SemiAutoRow,
		run: RoutingRun?
	) {
		val inlineRow = inlineRows.remove(row.id)
		if (inlineRow != null) {
			val decision = inlineRow.decision
			rejectionSink?.onOperatorRejected(
				OperatorRejection(
					decision.commandTypeName(),
					decision.extractTrainId(),
					call = null,
					author = inlineRow.correlation?.author,
					id = inlineRow.correlation?.id,
					tickIndex = inlineRow.correlation?.tickIndex
				)
			)
			return
		}
		val parents = IdentityHashMap<RoutedDecision, Unit>()
		row.heldBatch.commands.forEach { held -> run?.ledger?.take(held)?.let { parents[it] = Unit } }
		parents.keys.forEach { parent ->
			run?.ledger?.forgetParts(parent)
			rejectionSink?.onOperatorRejected(
				OperatorRejection(
					parent.commandTypeName(),
					parent.trainIdOf(),
					call = parent.command?.takeIf { parent.decision == null }?.let(CommandOutcomeText::callOf),
					author = parent.correlation.author,
					id = parent.correlation.id,
					tickIndex = parent.correlation.tickIndex
				)
			)
		}
	}
}
