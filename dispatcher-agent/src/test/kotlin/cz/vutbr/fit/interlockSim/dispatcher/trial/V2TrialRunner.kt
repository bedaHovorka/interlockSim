/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptTokenEstimate
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

/** What one trial gave (Issue #1630). */
class TrialRecord(
	val entry: CorpusEntry,
	/** Whether the rebuilt message at the step had the corpus hash; a trial whose message differs is void. */
	val messageMatches: Boolean,
	/** The model's calls at the step, judged, in order, with train names in their ordinal form. */
	val calls: List<TrialJudge.Judged>,
	/** The drain reach of the replayed legal calls, `null` before the replay. */
	val replay: ReplayRecord? = null,
	/**
	 * The failure that ended the trial's run, `null` when it ran to its end: the trial is marked failed, and the live
	 * check reruns it only when no model output came before it ([OllamaForwarding.rerunReason], R50).
	 */
	val runFailure: String? = null
) {
	val targetCalled: Boolean get() = calls.any { it.tool == entry.targetTool }
	val anyLegal: Boolean get() = calls.any { it.legal }
	val correctedAfterDenial: Boolean? get() = TrialJudge.correctedAfterDenial(calls)

	/**
	 * The interface defects of the trial: a call outside the surface, a code outside its row, a result over its cap, a
	 * result whose tool name is not its call's (the results are matched to the calls by position).
	 */
	fun defects(): List<String> =
		buildList {
			calls.filter { !it.inSurface }.forEach { add("call outside the surface: ${it.tool}") }
			calls.forEach { call ->
				TrialJudge.refusalOf(call.result)?.let { (code, _) ->
					if (call.inSurface && code !in TrialJudge.ALLOWED_CODES.getValue(call.tool)) {
						add("${call.tool}: code $code outside its ADR row")
					}
				}
				val result = call.result?.substringAfter(": ")
				val cap = if (TrialJudge.refusalOf(call.result) != null) REFUSAL_TOKENS else SUCCESS_TOKENS
				if (result != null && call.inSurface && PromptTokenEstimate.of(result) > cap) {
					add("${call.tool}: result of ${PromptTokenEstimate.of(result)} tokens over $cap: $result")
				}
			}
			calls.filter { it.result != null && !it.result.startsWith("Tool ${it.tool} returned") }.forEach {
				add("${it.tool}: the result at its position names another tool: ${it.result}")
			}
			replay?.defects?.let { addAll(it) }
		}

	private companion object {
		const val SUCCESS_TOKENS = 25
		const val REFUSAL_TOKENS = 35
	}
}

/** The offline replay of a trial's legal calls into the rebuilt state (Issue #1630). */
class ReplayRecord(
	/** The parents of the target cycle that reached the drain. */
	val drainedParents: Int,
	/** The outcomes published for them, by outcome id. */
	val outcomesById: Map<Any, Int>,
	/** The calls the tools accepted (a call over the action cap is refused before the hand-off). */
	val accepted: Int,
	/** The emergency commands of the target cycle that reached the drain (they have no parent and no outcome). */
	val emergencies: Int = 0,
	/** The failure that ended the replay's run (offline, no model), `null` when it ran to its end. */
	val runFailure: String? = null
) {
	val defects: List<String>
		get() =
			buildList {
				runFailure?.let { add("replay: the run failed: $it") }
				if (drainedParents + emergencies != accepted) {
					add("replay: $accepted accepted calls but $drainedParents parents and $emergencies emergencies drained")
				}
				outcomesById.filterValues { it != 1 }.forEach { (id, n) -> add("replay: $n outcomes for parent $id") }
				if (outcomesById.size != drainedParents) {
					add("replay: ${outcomesById.size} outcome ids for $drainedParents drained parents")
				}
			}
}

/**
 * The trial runner of the V2 check (Issue #1630, R47): a trial rebuilds the state of a corpus entry by running
 * [CorpusScript] to its step on [V2TrialRun] (the production agent path), lets [model] answer the step's cycle
 * through the real tools (pre-check on that step's snapshot, so every result text and size is the production one),
 * and ends the run two cycles later, after the cycle's batch was drained. [replay] then replays the legal calls into
 * the rebuilt state, offline and with no model, so they reach the hand-off, the translator and the drain.
 */
class V2TrialRunner(
	private val waitBoundSeconds: Long = V2TrialRun.SCRIPTED_WAIT_BOUND_SECONDS,
	private val toolMode: ToolMode = ToolMode.INLINED_TOOL_CALLS,
	private val track: (DefaultSimulationContext) -> DefaultSimulationContext = { it }
) {
	/** One trial of [entry] with [model] answering the target cycle. */
	fun trial(
		entry: CorpusEntry,
		model: ModelBackend
	): TrialRecord {
		val outcome = runTo(entry, model)
		val names = outcome.names
		val atStep = outcome.run.exchanges.filter { it.turn.tick == entry.step }
		val calls =
			atStep.flatMapIndexed { i, exchange ->
				// The next request carries one result per call of this reply, in call order, in either tool mode.
				val next = atStep.getOrNull(i + 1)
				val results = next?.let { V2TrialRun.toolResultsOfRequest(it.turn.requestBody) }.orEmpty()
				V2TrialRun.toolCallsOf(exchange.replyBody).mapIndexed { j, (tool, json) ->
					val result = results.getOrNull(j)
					val judged = TrialJudge.judge(tool, json, outcome.snapshot!!, outcome.run.routeTable, outcome.held, result)
					judged.copy(
						arguments = judged.arguments.mapValues { (_, v) -> names.canonical(v) },
						result = judged.result?.let(names::canonical)
					)
				}
			}
		return TrialRecord(entry, outcome.messageMatches, calls, runFailure = outcome.failure?.toString())
	}

	/** [record] with the drain reach of its legal calls replayed into the rebuilt state, offline. */
	fun replay(record: TrialRecord): TrialRecord {
		val legal = record.calls.filter { it.legal && it.tool != "no_op" }
		val outcome = runTo(record.entry, ReplayBackend(legal))
		val run = outcome.run
		val stamps =
			run.pipeline.stamps
				.stamps()
				.filter { it.observedTick == record.entry.step }
		// An emergency command has no parent and publishes no outcome: it completes once per command, through its stamp.
		val (emergencies, routed) = stamps.partition { it.emergencyPostedTick != null }
		val parents = IdentityHashMap<Any, Unit>()
		routed.forEach { parents[it.parent] = Unit }
		val outcomes =
			run.outcomes
				.filter { (tick, _) -> tick > record.entry.step }
				.groupingBy { it.second.id as Any }
				.eachCount()
		val accepted =
			run.exchanges
				.filter { it.turn.tick == record.entry.step }
				.flatMap { V2TrialRun.toolResultsOfRequest(it.turn.requestBody) }
				.count { V2TrialRun.TOOL_RESULT.containsMatchIn(it) && ERROR_RESULT !in it }
		return TrialRecord(
			record.entry,
			record.messageMatches && outcome.messageMatches,
			record.calls,
			ReplayRecord(parents.size, outcomes, accepted, emergencies.size, outcome.failure?.toString()),
			record.runFailure
		)
	}

	private class RunOutcome(
		val run: V2TrialRun,
		val names: CanonicalTrainNames,
		val messageMatches: Boolean,
		val snapshot: cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot?,
		val held: Set<String>,
		/** The failure that ended the run ([V2TrialRun.start]), `null` when it ran to its end. */
		val failure: Throwable?
	)

	private fun runTo(
		entry: CorpusEntry,
		model: ModelBackend
	): RunOutcome {
		val names = CanonicalTrainNames()
		var matches = false
		var snapshot: cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot? = null
		var held = emptySet<String>()
		lateinit var run: V2TrialRun
		val script = lazy { CorpusScript(run) }
		val backend =
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String =
					when {
						turn.tick < entry.step -> script.value.chat(turn)
						turn.tick == entry.step -> model.chat(NamedTurn(turn, names))
						else -> CorpusScript.DONE_REPLY
					}

				override fun other(
					path: String,
					body: String
				): String = model.other(path, body)
			}
		run = V2TrialRun(ceil(entry.simTime).toLong() + TAIL_SECONDS, backend, waitBoundSeconds, toolMode, track)
		run.onCycle = { tick, message ->
			val canonical = names.canonical(message)
			if (tick == entry.step) {
				matches = V2TrialCorpus.sha256(canonical) == entry.messageSha256
				snapshot = run.snapshot()
				held = run.heldTrains()
			}
		}
		val failure = run.start()
		if (snapshot == null) throw IllegalStateException("The run never reached step ${entry.step} of $entry", failure)
		return RunOutcome(run, names, matches, snapshot, held, failure)
	}

	/** Replays [calls] (train names in their ordinal form) one per turn, then ends the cycle. */
	private class ReplayBackend(
		private val calls: List<TrialJudge.Judged>
	) : ModelBackend {
		private val ids = AtomicInteger(REPLAY_ID_BASE)

		override fun chat(turn: ChatTurn): String {
			val call = calls.getOrNull(turn.turnInCycle) ?: return CorpusScript.DONE_REPLY
			val names = (turn as? NamedTurn)?.names
			val args = call.arguments.mapValues { (_, v) -> names?.real(v) ?: v }
			return CorpusScript.toolCallReply(TrialJudge.typedCall(call.tool, args), ids.incrementAndGet())
		}
	}

	companion object {
		/** Simulated seconds after the target step: the batch is drained at the next control step (2 s later). */
		const val TAIL_SECONDS: Long = 5L
		private const val REPLAY_ID_BASE = 100_000
		private const val ERROR_RESULT = "returned an error"
	}
}

/** A [ChatTurn] with the run's [CanonicalTrainNames], so a model backend can map ordinals to the run's names. */
class NamedTurn(
	turn: ChatTurn,
	val names: CanonicalTrainNames
) : ChatTurn(turn.tick, turn.cycleMessage, turn.turnInCycle, turn.requestBody, turn.lastContent)
