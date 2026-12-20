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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import java.util.concurrent.atomic.AtomicInteger

/**
 * The scripted dispatcher of the V2 trial corpus (Issue #1630), [SCRIPT_ID]: a deterministic function of the cycle
 * message and the run's state that answers each cycle on the V2 tools, with no model. Per cycle, in this order and
 * at most the profile's `maxActionsPerTick` calls:
 *
 * - `release_hold` of the train it holds, [HOLD_STEPS] ticks after the hold;
 * - every [HOLD_EVERY] ticks with no hold, the first `hold_train` among the active trains that passes the
 *   pre-check (so the corpus holds states with a hold in force, for `release_hold`);
 * - `approve_train` for the queued trains, up to the station's cap;
 * - `set_route` to the NEXT SECTION target of each active train the message offers one (not the held train);
 * - every [RENEW_EVERY] ticks, `renew_route` of the first live route.
 *
 * It never cancels or reroutes, so routes it set stay unentered for a few ticks, the states in which `cancel_route`
 * and `reroute` are legal moves.
 */
class CorpusScript(
	private val run: V2TrialRun,
	private val holdEvery: Long = HOLD_EVERY,
	private val admitCap: Int = Int.MAX_VALUE,
	private val learnVia: Boolean = false,
	private val routeHeldTrain: Boolean = false
) : ModelBackend {
	private var plan: List<String> = emptyList()

	/** With [learnVia]: the `via` an `AMBIGUOUS_TARGET` refusal offered first, per train and target (#1631). */
	private val viaOf = mutableMapOf<String, String>()
	private var held: String? = null
	private var heldSince = 0L
	private val ids = AtomicInteger()

	override fun chat(turn: ChatTurn): String {
		if (learnVia && turn.turnInCycle > 0) learnVia(plan.getOrNull(turn.turnInCycle - 1), turn.lastContent)
		if (turn.turnInCycle == 0) plan = planFor(turn.tick, turn.cycleMessage)
		return plan.getOrNull(turn.turnInCycle)?.let { toolCallReply(it, ids.incrementAndGet()) } ?: DONE_REPLY
	}

	private fun planFor(
		tick: Long,
		message: String
	): List<String> {
		val calls = mutableListOf<String>()
		val heldTrain = held
		val holdPort = run.execution.holdPort
		if (heldTrain != null && tick > heldSince + 1 && !holdPort.isHeld(heldTrain)) held = null
		held?.let {
			if (tick - heldSince >= HOLD_STEPS) {
				calls += call("release_hold", "train" to it)
				held = null
			}
		}
		if (held == null && tick % holdEvery == 0L) {
			validHold()?.let {
				calls += call("hold_train", "train" to it.train, "for_train" to it.forTrain, "clear_of" to it.clearOf)
				held = it.train
				heldSince = tick
			}
		}
		val (active, cap) = ACTIVE.find(message)?.destructured ?: return calls
		QUEUED
			.findAll(message)
			.take(minOf(cap.toInt(), admitCap) - active.toInt())
			.forEach { calls += call("approve_train", "trainId" to it.groupValues[1]) }
		HOP.findAll(message).forEach {
			val (train, target) = it.destructured
			if (routeHeldTrain || train != held) {
				val via = viaOf["$train\u0000$target"]
				calls +=
					if (via == null) {
						call("set_route", "train" to train, "target" to target)
					} else {
						call("set_route", "train" to train, "target" to target, "via" to via)
					}
			}
		}
		if (tick % RENEW_EVERY == 0L) {
			run
				.snapshot()
				.snapshot.routes
				.firstOrNull()
				?.let { calls += call("renew_route", "route" to it.routeId) }
		}
		return calls.take(run.profile.maxActionsPerTick)
	}

	/** Notes the first `via` an `AMBIGUOUS_TARGET` refusal of the `set_route` [call] offers, for its train and target. */
	private fun learnVia(
		call: String?,
		result: String
	) {
		if (call == null || !call.startsWith("set_route\u0000")) return
		val train = TRAIN_ARGUMENT.find(call)?.groupValues?.get(1) ?: return
		val target = TARGET_ARGUMENT.find(call)?.groupValues?.get(1) ?: return
		AMBIGUOUS_VIA
			.find(result)
			?.groupValues
			?.get(1)
			?.let { viaOf["$train\u0000$target"] = it }
	}

	/** The first `hold_train` among the active trains that passes the translator's pre-check, or `null`. */
	private fun validHold(): HighLevelCommand.HoldTrain? {
		val snapshot = run.snapshot()
		val active = snapshot.snapshot.trainPerceptions.map { it.trainId }
		if (active.size < 2) return null
		val points =
			run.routeTable.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.flatMap { listOfNotNull(it.toName, it.stationTrackName) }
				.distinct()
		return active
			.flatMap { train -> active.filter { it != train }.map { train to it } }
			.asSequence()
			.flatMap { (train, forTrain) -> points.asSequence().map { HighLevelCommand.HoldTrain(train, forTrain, it) } }
			.firstOrNull { CommandTranslator.preCheck(snapshot, run.routeTable, it) == null }
	}

	companion object {
		/** The corpus's script id. */
		const val SCRIPT_ID: String = "cervenyUjezd-v2-corpus-1"

		/** A hold is released this many ticks after it was set. */
		const val HOLD_STEPS: Long = 6L

		/** A hold is tried every this many ticks. */
		const val HOLD_EVERY: Long = 20L

		/** A live route is renewed every this many ticks. */
		const val RENEW_EVERY: Long = 15L

		/** The reply that ends a cycle with no further tool call. */
		const val DONE_REPLY: String =
			"""{"model":"qwen2.5:7b-instruct","message":{"role":"assistant","content":"Done."},"done":true,""" +
				""""done_reason":"stop","prompt_eval_count":900,"eval_count":5}"""

		private val TRAIN_ARGUMENT = Regex(""""train":"([^"]+)"""")
		private val TARGET_ARGUMENT = Regex(""""target":"([^"]+)"""")
		private val AMBIGUOUS_VIA = Regex("""AMBIGUOUS_TARGET.*?try: ([^,\s]+)""")
		private val ACTIVE = Regex("""Active \(approved\) trains right now: (\d+) / (\d+)""")
		private val QUEUED = Regex("""- (Train #\d+) \(queued\)""")
		private val HOP = Regex("""- (Train #\d+) \(active\)[^\n]*?set_route target "([^"]+)"""")

		/** The first active train of the cycle [message] and the target of its next `set_route`, or `null`. */
		fun nextHop(message: String): Pair<String, String>? =
			HOP.find(message)?.destructured?.let { (train, target) -> train to target }

		/** One tool call as the JSON of its arguments. */
		fun call(
			name: String,
			vararg arguments: Pair<String, String>
		): String = "$name\u0000" + arguments.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"$v\"" }

		/** The reply body that makes the tool call [call] ([CorpusScript.call]) as reply number [id]. */
		fun toolCallReply(
			call: String,
			id: Int
		): String = toolCallsReply(listOf(call), id)

		/** The reply body that makes every tool call of [calls] ([CorpusScript.call]), in order, as reply number [id]. */
		fun toolCallsReply(
			calls: List<String>,
			id: Int
		): String {
			val toolCalls =
				calls.withIndex().joinToString(",", "[", "]") { (i, call) ->
					val (name, arguments) = call.split('\u0000', limit = 2)
					val callId = if (calls.size == 1) "c$id" else "c$id-$i"
					"""{"id":"$callId","function":{"name":"$name","arguments":$arguments}}"""
				}
			return """{"model":"qwen2.5:7b-instruct","message":{"role":"assistant","content":"","tool_calls":""" +
				"""$toolCalls},"done":true,"done_reason":"stop","prompt_eval_count":900,"eval_count":5}"""
		}
	}
}
