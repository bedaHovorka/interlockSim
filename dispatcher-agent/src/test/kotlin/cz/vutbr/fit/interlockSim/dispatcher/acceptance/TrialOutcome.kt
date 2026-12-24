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
import kotlinx.serialization.Serializable

/** The acceptance items whose trials are kept in the ledger (Issue #1631). */
enum class TrialItem {
	/** Item 2: legal calls on recorded cycle messages, no leak. */
	L1,

	/** Item 3: correction after an injected typed denial. */
	L2,

	/** Item 4: 3 actions then a text end. */
	L3
}

/** One judged call of a trial, as the ledger keeps it. */
@Serializable
data class JudgedCall(
	val tool: String,
	val arguments: Map<String, String>,
	val legal: Boolean,
	val schemaValid: Boolean,
	val preCheckCode: String? = null,
	val result: String? = null
)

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
	val runFailure: String? = null
) {
	val modelCalls: List<JudgedCall> get() = if (injected) calls.drop(1) else calls
	val anyLegal: Boolean get() = modelCalls.any { it.legal }
	val leaks: Int get() = facts.sumOf { it.leaks.size }

	/** The calls written in the thinking that are no leak (Issue #1804). */
	val thinkingCalls: Int get() = facts.sumOf { it.thinkingCalls.size }

	/** The cycle's wall time: the sum of its calls' wall times. */
	val cycleWallMs: Double get() = facts.sumOf { it.wallMs }

	companion object {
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
				runFailure = record.runFailure
			)
		}

		private fun callOf(j: TrialJudge.Judged): JudgedCall =
			JudgedCall(j.tool, j.arguments, j.legal, j.schemaValid, j.preCheckCode, j.result)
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
