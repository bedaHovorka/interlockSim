/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.command.translate.TranslationRefusal
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * The command pipeline of an inline arm on one thread (command-model ADR part 1 §1-§2): translate against
 * the tick's published snapshot, post the batch to the [LowLevelCommandQueue] in one call, and drain it at
 * the same tick. So O = N = D for every command, and D − N is 0.
 *
 * Inline arms are the rule-based arms (`ExampleRegistry.wireDispatcherAgent` with its
 * `barrierControlStep`), the `*Sync` twins and `:fast-sim` (`wireSynchronousDispatcher`) and the CI twins
 * (`wireInlineCommandSource`). They have no high-level queue: they call [run] inside the control step, on
 * the simulation thread, after the tick's observation is published (step 4 of `ShuntingLoop.iteration`).
 * Until #1481 the LLM arm runs the same pipeline at its drain, on today's timing.
 *
 * Not thread-safe: called on the simulation thread only.
 *
 * @param routeTable the #1471 route table the translator reads; only V2 commands read it
 * @param executor carries out each drained command against live state
 * @param queue the low-level queue; the arm's own, never shared with `ActuatorCommandQueue` (ADR part 1 §1)
 * @param commitObserver sees every commit (the stamps of ADR part 1 §2); tests pin O = N = D with it
 * @param emergency the arm's emergency channel (Issue #1484): a restricting command the translator gives is posted
 *   to its queue and carried out by the same drain, first (P = D on an inline arm). Without a channel such a
 *   command is refused at translation (`DROPPED_INVALID`), never dropped silently
 * @since Issue #1480 (Goal 9B SP5.7)
 */
class InlineCommandPipeline(
	private val routeTable: RouteTable,
	executor: LowLevelCommandExecutor,
	private val queue: LowLevelCommandQueue = LowLevelCommandQueue(),
	private val commitObserver: (CommandCommit) -> Unit = {},
	private val emergency: EmergencyChannel? = null
) {
	private val drain = LowLevelDrain(queue, executor, emergency = emergency)

	/**
	 * Translates [commands] against [snapshot] (N), posts the batch and drains it at D = N. [onCommit] sees
	 * each command right after it is carried out.
	 *
	 * @param author the batch's author; `null` only for an unattributed command (#1477)
	 * @param cycleId the cycle the commands come from
	 * @param firstParentSeq the position of the first command in its cycle's high-level batch
	 */
	fun run(
		snapshot: DispatchLoopSnapshot,
		commands: List<HighLevelCommand>,
		author: ActionAuthor?,
		cycleId: Long,
		firstParentSeq: Long = 0L,
		onCommit: (CommandCommit) -> Unit = {}
	): InlineCycle {
		val translation =
			CommandTranslator.translate(
				snapshot,
				routeTable,
				commands,
				author,
				cycleId,
				firstParentSeq = firstParentSeq
			)
		if (translation.batch.commands.isNotEmpty()) queue.post(translation.batch)
		val unposted = postEmergency(translation.emergency, cycleId, snapshot.tick)
		val commits =
			drain.drainAt(snapshot.tick) { commit ->
				commitObserver(commit)
				onCommit(commit)
			}
		val noChannel =
			unposted.map { command ->
				TranslationRefusal(
					command.parentSeq,
					commands[(command.parentSeq - firstParentSeq).toInt()],
					snapshot.tick,
					Denial.Plain(
						DenialCode.DROPPED_INVALID,
						"${command::class.simpleName} needs the emergency channel, which this arm does not have"
					)
				)
			}
		return InlineCycle(translation.refusals + noChannel, translation.emergency, commits)
	}

	/**
	 * Posts [batch], translated earlier (a SEMI_AUTO row approved by the operator, Issue #1619), and drains it at
	 * [drainTick] (D); its N stays the tick it was translated at, so D − N above K is refused `STALE_SNAPSHOT`.
	 * [onCommit] sees each command right after it is carried out.
	 */
	fun runTranslated(
		batch: LowLevelBatch,
		drainTick: Long,
		onCommit: (CommandCommit) -> Unit = {}
	): List<CommandCommit> {
		queue.post(batch)
		return drain.drainAt(drainTick) { commit ->
			commitObserver(commit)
			onCommit(commit)
		}
	}

	/**
	 * The drain of a control step with no command to translate (Issue #1484): the emergency channel is drained at
	 * every drain, so an arm calls this at every control step; with no channel, or nothing posted, it does nothing.
	 */
	fun drainEmergency(
		tick: Long,
		onCommit: (CommandCommit) -> Unit = {}
	): List<CommandCommit> {
		val channel = emergency ?: return emptyList()
		if (channel.queue.pendingPosts() == 0) return emptyList()
		return drain.drainAt(tick) { commit ->
			commitObserver(commit)
			onCommit(commit)
		}
	}

	/** Posts [restricting] of cycle [cycleId] to the emergency channel; returns the commands it could not post. */
	private fun postEmergency(
		restricting: List<LowLevelCommand.Restricting>,
		cycleId: Long,
		tick: Long
	): List<LowLevelCommand.Restricting> {
		val channel = emergency ?: return restricting
		restricting.forEach { channel.queue.post(it, EmergencyCycle(cycleId, tick, tick)) }
		return emptyList()
	}
}

/**
 * One inline cycle: what the translator refused, the restricting commands it kept out of the batch, and
 * the commits of the drain.
 *
 * @property refusals the translator's refusals at N
 * @property emergency the restricting commands the translator gave (#1484): posted to the arm's emergency channel,
 *   or refused in [refusals] when the arm has none
 * @property commits the drained commands with their results, in drain order
 * @since Issue #1480 (Goal 9B SP5.7)
 */
data class InlineCycle(
	val refusals: List<TranslationRefusal>,
	val emergency: List<LowLevelCommand.Restricting>,
	val commits: List<CommandCommit>
)
