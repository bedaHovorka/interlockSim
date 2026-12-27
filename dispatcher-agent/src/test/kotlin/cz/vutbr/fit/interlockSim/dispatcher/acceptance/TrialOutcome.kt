/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialJudge
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialRecord
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialRunner
import kotlinx.serialization.Serializable

/** The acceptance items whose trials are kept in the ledger (Issue #1631). */
enum class TrialItem {
	/** Item 2: legal calls on recorded cycle messages, no leak. */
	L1,

	/** Item 3: correction after an injected typed denial. */
	L2,

	/** Item 4: a cycle of valid calls that takes the asked action and closes with a text end. */
	L3
}

/** What the model did straight after the injected denial of an L2 trial (Issue #1828), as the L2 figure splits it. */
enum class DenialAnswer(
	val corrected: Boolean
) {
	/** A legal call other than `no_op`, not the refused one again. */
	ACTION(true),

	/** A legal `no_op` where the cycle message asks for no action, or after a denial of class `WAIT`. */
	NO_OP(true),

	/** A legal `no_op` although the cycle message asks for an action, or may ask for one (not known). */
	MISSED_NO_OP(false),

	/** The refused call again, or a call that is not legal. */
	WRONG_CALL(false),

	/** A call Koog dropped without running it ([JudgedCall.lost]). */
	LOST_CALL(false),

	/** No further call. */
	NO_CALL(false)
}

/** One judged call of a trial, as the ledger keeps it. */
@Serializable
data class JudgedCall(
	val tool: String,
	val arguments: Map<String, String>,
	val legal: Boolean,
	val schemaValid: Boolean,
	val preCheckCode: String? = null,
	val result: String? = null,
	/** Whether Koog dropped the call without running it ([TrialJudge.Judged.lost], Issue #1828): never [legal]. */
	val lost: Boolean = false
) {
	/** Whether the tool took the call: it has a result, and the result is no refusal and no other tool error. */
	val wasAccepted: Boolean
		get() = result != null && TrialJudge.refusalOf(result) == null && V2TrialRunner.ERROR_RESULT !in result
}

/**
 * One finished trial of the acceptance test (Issue #1631), the unit of the ledger (`trials.jsonl`): what the judge
 * read and the facts of each model call. A trial is finished when the model answered, whatever it answered (R50);
 * an infrastructure failure gives no outcome (see [InfraEvent]).
 */
@Serializable
data class TrialOutcome(
	val id: String,
	val cell: String,
	val item: TrialItem,
	val corpus: String,
	val targetTool: String,
	val step: Long,
	val trafficSeed: Long,
	/** The sampling seed of a JSON-plan trial; `null` where the mode has none. */
	val samplingSeed: Long? = null,
	val messageSha256: String,
	val calls: List<JudgedCall>,
	val injected: Boolean,
	/** The verdict of [TrialJudge.correctedAfterDenial], which does not know [asksForAction]; L2 reads [denialAnswer]. */
	val correctedAfterDenial: Boolean? = null,
	/** The model's `/api/chat` calls in the judged cycle. */
	val turns: Int,
	val endedWithText: Boolean,
	/** In the JSON-plan mode, whether the answer parsed as the plan object; `null` in the tool-calling modes. */
	val answerParsed: Boolean? = null,
	val facts: List<OllamaCallFacts>,
	/** An infrastructure failure after the model's first output: noted, the trial is kept (R50). */
	val failureAfterOutput: String? = null,
	/** The failure that ended the trial's run after the model answered, `null` when it ran to its end. */
	val runFailure: String? = null,
	/**
	 * Whether the cycle message asks for an action ([TrialJudge.asksForAction], Issue #1828); `null` in a ledger line
	 * written before the field, which items 3 and 4 read as "asks", the stricter case.
	 */
	val asksForAction: Boolean? = null
) {
	val modelCalls: List<JudgedCall> get() = if (injected) calls.drop(1) else calls
	val anyLegal: Boolean get() = modelCalls.any { it.legal }

	/**
	 * The model's accepted actions (Issue #1828): the calls other than `no_op` whose result is there and is neither a
	 * refusal nor another tool error (a cut reply's call, a hand-off of an ended run). A JSON plan's results are not
	 * recorded, so there a call counts when its pre-check passes ([JudgedCall.legal]).
	 */
	val acceptedActions: Int get() = modelCalls.count { it.tool != NO_OP && if (jsonPlan) it.legal else it.wasAccepted }

	/** The model's refused calls; in a JSON plan the calls whose pre-check refuses. */
	val refusedCalls: Int
		get() = modelCalls.count { if (jsonPlan) it.preCheckCode != null else TrialJudge.refusalOf(it.result) != null }

	/** The model's legal calls other than `no_op`: with 2 or more, the cycle shows a multi-call (Issue #1828). */
	val legalActions: Int get() = modelCalls.count { it.legal && it.tool != NO_OP }

	/** The model's calls Koog dropped without running them (Issue #1828); always 0 in the JSON-plan mode. */
	val lostCalls: Int get() = modelCalls.count { it.lost }

	/** What the model did straight after the injected denial (L2). */
	val denialAnswer: DenialAnswer
		get() {
			val next = modelCalls.firstOrNull() ?: return DenialAnswer.NO_CALL
			val legalNoOp = next.tool == NO_OP && next.legal
			return when {
				next.lost -> DenialAnswer.LOST_CALL

				correctedAfterDenial == true -> if (legalNoOp) DenialAnswer.NO_OP else DenialAnswer.ACTION

				// No denial was read (null), so there is nothing a no_op could correct.
				legalNoOp && correctedAfterDenial == false && asksForAction == false -> DenialAnswer.NO_OP

				legalNoOp -> DenialAnswer.MISSED_NO_OP

				else -> DenialAnswer.WRONG_CALL
			}
		}

	private val jsonPlan: Boolean get() = answerParsed != null

	val leaks: Int get() = facts.sumOf { it.leaks.size }

	/** The calls written in the thinking that are no leak (Issue #1804). */
	val thinkingCalls: Int get() = facts.sumOf { it.thinkingCalls.size }

	/** The cycle's wall time: the sum of its calls' wall times. */
	val cycleWallMs: Double get() = facts.sumOf { it.wallMs }

	companion object {
		private const val NO_OP = "no_op"

		/** The outcome of [record], judged in [cell] for [item]; JSON-plan content is the answer, so it is no leak. */
		fun of(
			id: String,
			cell: String,
			item: TrialItem,
			record: TrialRecord,
			messageSha256: String,
			failureAfterOutput: String? = null
		): TrialOutcome {
			val jsonPlan = record.answerParsed != null
			return TrialOutcome(
				id = id,
				cell = cell,
				item = item,
				corpus = record.entry.example,
				targetTool = record.entry.targetTool,
				step = record.entry.step,
				trafficSeed = record.entry.seed,
				samplingSeed = record.samplingSeed,
				messageSha256 = messageSha256,
				calls = record.calls.map(::callOf),
				injected = record.injected,
				correctedAfterDenial = record.correctedAfterDenial,
				turns = record.exchanges.size,
				endedWithText = record.endedWithText,
				answerParsed = record.answerParsed,
				facts = record.exchanges.map { OllamaCallFacts.of(it, ToolSurface.V2.toolNames, contentLeaks = !jsonPlan) },
				failureAfterOutput = failureAfterOutput,
				runFailure = record.runFailure,
				asksForAction = record.asksForAction
			)
		}

		private fun callOf(j: TrialJudge.Judged): JudgedCall =
			JudgedCall(j.tool, j.arguments, j.legal, j.schemaValid, j.preCheckCode, j.result, j.lost)
	}
}

/** An infrastructure failure of one attempt of a trial or a set (R50): it is rerun, and counted. */
@Serializable
data class InfraEvent(
	val id: String,
	val cause: InfraCause,
	val detail: String
)

/** The infrastructure failures R50 reruns. A model answer, empty or wrong, is never one of them. */
enum class InfraCause {
	/** A machine-state check failed. */
	MACHINE_STATE,

	/** A transport error or an HTTP failure before any model output. */
	TRANSPORT,

	/** The rebuilt message differs from the hash recorded before the first trial (the harness is not deterministic). */
	MESSAGE_MISMATCH,

	/** The harness crashed. */
	HARNESS_CRASH
}
