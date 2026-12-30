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
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptTokenEstimate
import cz.vutbr.fit.interlockSim.dispatcher.executor.ToolCallTextRemovingPromptExecutor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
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
	val runFailure: String? = null,
	/** The `/api/chat` exchanges the model answered in the judged cycle (Issue #1631: turns, leaks, timing). */
	val exchanges: List<ChatExchange> = emptyList(),
	/** The sampling seed of a JSON-plan trial, `null` in the tool-calling modes (Issue #1631). */
	val samplingSeed: Long? = null,
	/** Whether the judged cycle's first call was the harness's injected refused call (L2 of Issue #1631). */
	val injected: Boolean = false,
	/** In the JSON-plan mode: whether the model's answer parsed as the plan object; `null` in the tool-calling modes. */
	val answerParsed: Boolean? = null,
	/** The rebuilt message at the step in the form the corpus hashes (canonical names, tool-calling closing line). */
	val stepMessage: String? = null,
	/**
	 * Whether the message of the judged cycle asks for an action ([TrialJudge.asksForAction], Issue #1828). It is the
	 * message the model answered: in an L2 trial of the JSON-plan mode the one after [stepMessage]'s.
	 */
	val asksForAction: Boolean? = null
) {
	/** The model's own calls: [calls] without the injected one. */
	val modelCalls: List<TrialJudge.Judged> get() = if (injected) calls.drop(1) else calls

	/**
	 * Whether the judged cycle ended with a real text end (L3 of Issue #1631, every mode): the last reply parses, calls
	 * no tool, has a non-blank `message.content` and `done_reason == "stop"` ([V2TrialRun.isTextEnd]). An empty, a
	 * malformed or a cut (`done_reason=length`) reply is no text end.
	 */
	val endedWithText: Boolean
		get() = exchanges.lastOrNull()?.let { V2TrialRun.isTextEnd(it.replyBody) } ?: false

	val targetCalled: Boolean get() = modelCalls.any { it.tool == entry.targetTool }
	val anyLegal: Boolean get() = modelCalls.any { it.legal }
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
	private val track: (DefaultSimulationContext) -> DefaultSimulationContext = { it },
	private val profile: DispatcherModelProfile = V2TrialRun.defaultProfileOnV2().copy(toolMode = toolMode),
	private val network: TrialNetwork = TrialNetwork.CERVENY_UJEZD
) {
	private val jsonPlan: Boolean get() = profile.toolMode == ToolMode.JSON_PLAN

	/**
	 * One trial of [entry] with [model] answering the target cycle. The rebuilt message must have [expectedSha256] (the
	 * corpus hash, or the hash the harness recorded for the cell's profile before its first trial, Issue #1631).
	 *
	 * With [injectDenial] (L2 of Issue #1631) the harness makes the cycle's first call, a refused `set_route` to an
	 * endpoint that does not exist (of an unknown train when no train is active), so the model
	 * reads a real typed denial: in the tool-calling modes as the result of that call in the same cycle, in the
	 * JSON-plan mode as the result line that leads the next cycle message, which the model then answers.
	 */
	fun trial(
		entry: CorpusEntry,
		model: ModelBackend,
		expectedSha256: String = entry.messageSha256,
		injectDenial: Boolean = false,
		samplingSeed: Long = V2TrialRun.DEFAULT_SAMPLING_SEED
	): TrialRecord {
		val judgeTick = if (jsonPlan && injectDenial) entry.step + 1 else entry.step
		return runTo(entry, model, expectedSha256, judgeTick, injectDenial, samplingSeed) {
			judged(entry, it, judgeTick, injectDenial, samplingSeed)
		}
	}

	/** The record of the trial of [entry] from its run [outcome], whose judged cycle is [judgeTick]. */
	private fun judged(
		entry: CorpusEntry,
		outcome: RunOutcome,
		judgeTick: Long,
		injectDenial: Boolean,
		samplingSeed: Long
	): TrialRecord {
		val names = outcome.names
		val atJudge = firstCycle(outcome.run.exchanges.filter { it.turn.tick == judgeTick })
		val modelExchanges = atJudge.drop(if (injectDenial && !jsonPlan) 1 else 0)
		val canonical = { judged: TrialJudge.Judged ->
			judged.copy(
				arguments = judged.arguments.mapValues { (_, v) -> names.canonical(v) },
				result = judged.result?.let(names::canonical)
			)
		}
		val judge = { tool: String, json: JsonObject, result: String? ->
			val snapshot = outcome.snapshot!!
			canonical(
				TrialJudge.judge(tool, json, snapshot, outcome.run.routeTable, outcome.held, outcome.approvable, result)
			)
		}
		val (calls, parsed) =
			if (jsonPlan) {
				jsonPlanCalls(outcome, entry, judgeTick, injectDenial, judge)
			} else {
				val deadlineNanos = TimeUnit.SECONDS.toNanos(profile.inferenceTimeoutSeconds)
				toolCalls(atJudge, deadlineNanos, judgeTick in outcome.run.failedCycles, judge) to null
			}
		return TrialRecord(
			entry,
			outcome.messageMatches,
			calls,
			exchanges = modelExchanges,
			samplingSeed = samplingSeed.takeIf { jsonPlan },
			injected = injectDenial,
			answerParsed = parsed,
			stepMessage = outcome.stepMessage,
			runFailure = outcome.failure?.toString(),
			asksForAction = outcome.asksForAction
		)
	}

	/**
	 * The JSON-plan answer of the judged cycle as calls, each judged with its raw JSON arguments (the typed check of
	 * [TrialJudge.judge]); an answer the production parser refuses ([JsonPlanReplies.actionsOf]) is no plan and makes no
	 * call. With an injected denial, the injected call leads.
	 */
	private fun jsonPlanCalls(
		outcome: RunOutcome,
		entry: CorpusEntry,
		judgeTick: Long,
		injected: Boolean,
		judge: (String, JsonObject, String?) -> TrialJudge.Judged
	): Pair<List<TrialJudge.Judged>, Boolean> {
		val answer = outcome.run.exchanges.firstOrNull { it.turn.tick == judgeTick }
		val actions = answer?.let { JsonPlanReplies.actionsOf(it.replyBody) }
		val modelCalls = actions.orEmpty().map { (tool, args) -> judge(tool, args, null) }
		if (!injected) return modelCalls to (actions != null)
		val injectedExchange = outcome.run.exchanges.firstOrNull { it.turn.tick == entry.step }
		val first = injectedExchange?.let { JsonPlanReplies.actionsOf(it.replyBody)?.firstOrNull() }
		if (first == null) return modelCalls to (actions != null)
		val (tool, args) = first
		val result = answer?.turn?.lastContent?.let(JsonPlanReplies::firstResultLine)
		val strings =
			args.mapValues { (_, v) ->
				outcome.names.canonical((v as? JsonPrimitive)?.contentOrNull ?: v.toString())
			}
		val injectedCall = TrialJudge.Judged(tool, strings, true, true, null, false, result)
		return listOf(injectedCall) + modelCalls to (actions != null)
	}

	/** [record] with the drain reach of its legal calls replayed into the rebuilt state, offline (tool-calling modes). */
	fun replay(record: TrialRecord): TrialRecord {
		val legal = record.modelCalls.filter { it.legal && it.tool != "no_op" }
		return runTo(record.entry, ReplayBackend(legal), record.entry.messageSha256, record.entry.step, false, 0L) {
			replayed(record, it)
		}
	}

	/** [record] with the drain reach of its replay's run [outcome]. */
	private fun replayed(
		record: TrialRecord,
		outcome: RunOutcome
	): TrialRecord {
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
			record.runFailure,
			record.exchanges,
			record.samplingSeed,
			record.injected,
			record.answerParsed,
			record.stepMessage,
			record.asksForAction
		)
	}

	private class RunOutcome(
		val run: V2TrialRun,
		val names: CanonicalTrainNames,
		val messageMatches: Boolean,
		val snapshot: cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot?,
		val held: Set<String>,
		/** The trains the judged cycle's message asks to approve ([TrialJudge.approvableIn]). */
		val approvable: Set<String>,
		/** Whether the judged cycle's message asks for an action ([TrialJudge.asksForAction]). */
		val asksForAction: Boolean,
		/** The failure that ended the run ([V2TrialRun.start]), `null` when it ran to its end. */
		val failure: Throwable?,
		val stepMessage: String?
	)

	/** Runs [entry]'s state with [model] and reads the run with [read] before it is closed. */
	@Suppress("LongParameterList")
	private fun <T> runTo(
		entry: CorpusEntry,
		model: ModelBackend,
		expectedSha256: String,
		judgeTick: Long,
		injectDenial: Boolean,
		samplingSeed: Long,
		read: (RunOutcome) -> T
	): T {
		val names = CanonicalTrainNames()
		var matches = false
		var stepMessage: String? = null
		var snapshot: cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot? = null
		var held = emptySet<String>()
		var approvable = emptySet<String>()
		var asksForAction = true
		lateinit var run: V2TrialRun
		val script = lazy { CorpusScript(run, network.holdEvery, network.admitCap, network.learnVia, network.routeHeldTrain) }
		val backend =
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String =
					when {
						turn.tick < entry.step -> {
							script.value.chat(turn)
						}

						turn.tick == entry.step && injectDenial && (jsonPlan || turn.turnInCycle == 0) -> {
							injectedReply(turn.cycleMessage)
						}

						turn.tick in entry.step..judgeTick -> {
							model.chat(NamedTurn(turn, names))
						}

						jsonPlan -> {
							JsonPlanReplies.EMPTY_PLAN_REPLY
						}

						else -> {
							CorpusScript.DONE_REPLY
						}
					}

				override fun other(
					path: String,
					body: String
				): String = model.other(path, body)
			}
		run =
			V2TrialRun(
				ceil(entry.simTime).toLong() + TAIL_SECONDS + (judgeTick - entry.step) * CONTROL_STEP_SECONDS,
				backend,
				waitBoundSeconds,
				toolMode,
				track,
				profile = profile,
				network = network,
				jsonPlanFrom = entry.step,
				samplingSeed = samplingSeed,
				trafficSeed = entry.seed
			)
		return run.use {
			run.onCycle = { tick, message ->
				val canonical = names.canonical(message)
				// The first cycle at a tick is the judged one: a cycle that ends without success (iterations exhausted, a
				// timeout) is followed by another at the same tick, whose message no longer carries the consumed outcomes.
				if (tick == entry.step && stepMessage == null) {
					val form = JsonPlanReplies.toolCallingForm(canonical)
					stepMessage = form
					matches = V2TrialCorpus.sha256(form) == expectedSha256
				}
				if (tick == judgeTick && snapshot == null) {
					snapshot = run.snapshot()
					held = run.heldTrains()
					approvable = TrialJudge.approvableIn(message)
					asksForAction = TrialJudge.asksForAction(message)
				}
			}
			val failure = run.start()
			if (snapshot == null) throw IllegalStateException("The run never reached step $judgeTick of $entry", failure)
			read(RunOutcome(run, names, matches, snapshot, held, approvable, asksForAction, failure, stepMessage))
		}
	}

	/**
	 * The harness's refused first call of an L2 trial (see [trial]): a `set_route` of the first active train to an
	 * endpoint that does not exist (`UNKNOWN_ENDPOINT`), or of an unknown train when none is active (`UNKNOWN_TRAIN`);
	 * both are typed denials of the V2 surface.
	 */
	private fun injectedReply(cycleMessage: String): String {
		val train = ACTIVE_TRAIN.find(cycleMessage)?.groupValues?.get(1) ?: INJECTED_TRAIN
		val args = mapOf("train" to train, "target" to INJECTED_TARGET)
		return if (jsonPlan) {
			JsonPlanReplies.reply(listOf("set_route" to args))
		} else {
			CorpusScript.toolCallReply(CorpusScript.call("set_route", *args.toList().toTypedArray()), INJECTED_ID)
		}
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

		/** Simulated seconds per control step of the lock-stepped run. */
		private const val CONTROL_STEP_SECONDS: Long = 2L
		private const val REPLAY_ID_BASE = 100_000
		private const val INJECTED_ID = 900_000

		/** What the result of every refused or failed tool call says (`ToolResultRewritingPromptExecutor`). */
		const val ERROR_RESULT: String = "returned an error"

		/** The endpoint of the injected `set_route`: no point of any network has this name. */
		const val INJECTED_TARGET: String = "no-such-endpoint"

		/** The train of the injected `set_route` when no train is active. */
		const val INJECTED_TRAIN: String = "Train #999999"
		private val ACTIVE_TRAIN = Regex("""- (Train #\d+) \(active\)""")

		/**
		 * The tool calls of the judged cycle [atStep], each judged with its JSON arguments as sent (the typed check of
		 * [TrialJudge.judge]) and with its own result: the next request carries one result per call of this reply, in
		 * call order, in either tool mode ([V2TrialRun.toolResultsOfRequest]). The calls of a last reply that Koog
		 * dropped ([dropsCalls]) are lost and not legal, whatever their tool.
		 */
		fun toolCalls(
			atStep: List<ChatExchange>,
			deadlineNanos: Long,
			cycleFailed: Boolean,
			judge: (String, JsonObject, String?) -> TrialJudge.Judged
		): List<TrialJudge.Judged> {
			val lastDropped = dropsCalls(atStep, deadlineNanos, cycleFailed)
			return atStep.flatMapIndexed { i, exchange ->
				val next = atStep.getOrNull(i + 1)
				val results = next?.let { V2TrialRun.toolResultsOfRequest(it.turn.requestBody) }.orEmpty()
				V2TrialRun.toolCallsOf(exchange.replyBody).mapIndexed { j, (tool, json) ->
					val judged = judge(tool, json, results.getOrNull(j))
					if (next == null && lastDropped) judged.copy(legal = false, lost = true) else judged
				}
			}
		}

		/**
		 * Whether Koog dropped the tool calls of the last reply of [cycle], the exchanges of one tool-calling cycle in
		 * order, without running them (Issue #1828). The production agent on V2 prevents that
		 * ([ToolCallTextRemovingPromptExecutor], which explains the Koog edge order), so this finds a loss only if that
		 * stops working. The signal, all of:
		 * - it is the cycle's last reply, so no later request carries a result;
		 * - it answers a tool result (`turnInCycle > 0`): the calls beside text in a cycle's first reply do run;
		 * - it has `tool_calls` and a `content` that is not empty (a blank one counts: Koog makes a text part of it);
		 * - the cycle did not fail: a dropped call ends the cycle as a success.
		 *
		 * The other calls without a result are not lost, and their legality is judged as before:
		 * - a cycle that failed ([cycleFailed]), above all one cut by `maxAgentIterations`, which may end at a reply
		 *   with text and calls;
		 * - a timed-out cycle: the last reply came at or after the deadline, so the model's time in [cycle] has reached
		 *   [deadlineNanos], the profile's inference timeout, which bounds the whole cycle.
		 *
		 * Known limit: if the first attempt fails after a reply with text and a call, and the retry succeeds, that call
		 * is marked lost. It is a false alarm, never a hidden loss.
		 */
		fun dropsCalls(
			cycle: List<ChatExchange>,
			deadlineNanos: Long,
			cycleFailed: Boolean
		): Boolean {
			val last = cycle.lastOrNull() ?: return false
			return !cycleFailed &&
				last.turn.turnInCycle > 0 &&
				V2TrialRun.toolCallsOf(last.replyBody).isNotEmpty() &&
				V2TrialRun.hasContent(last.replyBody) &&
				cycle.sumOf { it.wallNanos } < deadlineNanos
		}

		/** The exchanges of the first cycle in [atTick] (a tick's exchanges, in order): up to the next cycle start. */
		private fun firstCycle(atTick: List<ChatExchange>): List<ChatExchange> {
			val next = atTick.drop(1).indexOfFirst { it.turn.turnInCycle == 0 }
			return if (next < 0) atTick else atTick.take(next + 1)
		}
	}
}

/** A [ChatTurn] with the run's [CanonicalTrainNames], so a model backend can map ordinals to the run's names. */
class NamedTurn(
	turn: ChatTurn,
	val names: CanonicalTrainNames
) : ChatTurn(turn.tick, turn.cycleMessage, turn.turnInCycle, turn.requestBody, turn.lastContent)
