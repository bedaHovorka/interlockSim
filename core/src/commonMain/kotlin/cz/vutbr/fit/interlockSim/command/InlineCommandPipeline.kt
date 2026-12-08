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
 * @since Issue #1480 (Goal 9B SP5.7)
 */
class InlineCommandPipeline(
	private val routeTable: RouteTable,
	executor: LowLevelCommandExecutor,
	private val queue: LowLevelCommandQueue = LowLevelCommandQueue(),
	private val commitObserver: (CommandCommit) -> Unit = {}
) {
	private val drain = LowLevelDrain(queue, executor)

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
		val commits =
			drain.drainAt(snapshot.tick) { commit ->
				commitObserver(commit)
				onCommit(commit)
			}
		return InlineCycle(translation.refusals, translation.emergency, commits)
	}
}

/**
 * One inline cycle: what the translator refused, the restricting commands it kept out of the batch, and
 * the commits of the drain.
 *
 * @property refusals the translator's refusals at N
 * @property emergency the restricting commands for the emergency channel (#1484); no inline arm writes one yet
 * @property commits the drained commands with their results, in drain order
 * @since Issue #1480 (Goal 9B SP5.7)
 */
data class InlineCycle(
	val refusals: List<TranslationRefusal>,
	val emergency: List<LowLevelCommand.Restricting>,
	val commits: List<CommandCommit>
)
