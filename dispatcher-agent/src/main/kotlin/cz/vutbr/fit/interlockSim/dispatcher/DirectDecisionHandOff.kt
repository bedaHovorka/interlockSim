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
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Where an applier takes the decisions it carries out at the control step: the [DirectDecisionHandOff] of a
 * rule-based arm, or [NoDecisionChannel] on a routed arm, whose decisions take the routing thread instead.
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
fun interface DecisionSource {
	/** Every decision handed over and not taken yet, in hand-over order. Simulation thread only. */
	fun drain(): List<HighLevelCommand>
}

/**
 * Both ends of a decision hand-over: what a driver posts to and an applier drains. The [DirectDecisionHandOff] and
 * [NoDecisionChannel] are both.
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
interface DecisionChannel :
	DecisionPoster,
	DecisionSource

/**
 * The direct hand-off of a rule-based arm of the agent stack (Issue #1483; ADR part 1 §1, "Inline arms"): the
 * driver thread hands each cycle's decisions over, and the applier takes them on the simulation thread at the
 * control step — for the lock-stepped console arm right after the `barrierSemaphore` acquire — and translates them
 * inline. It replaced the old cross-thread queue on these arms; Issue #1620 removed that queue.
 *
 * Each decision is registered in [correlationMap] before it is published (register before publish), so the applier
 * correlates it to its author, reason and cycle. It has no capacity limit: the barrier hands over one cycle per
 * control step.
 *
 * **One run** (Issue #1585 PR 2, closing #1571 path 4): the wiring builds one per context and one context runs once,
 * so decisions handed over and never drained cannot reach a later run. When the context's [DispatcherRuntime] stops,
 * it ends this hand-off's run ([endRun]); a post after that is refused, counted and logged ([RunHandOff]).
 *
 * @param correlationMap the context's correlation map, or `null` for none
 * @since Issue #1483 (Goal 9B SP5.10)
 */
class DirectDecisionHandOff(
	private val correlationMap: CommandCorrelationMap? = null
) : DecisionChannel,
	RunHandOff {
	private val pending = ConcurrentLinkedQueue<HighLevelCommand>()
	private val endedRun = EndedRunRefusals("direct decision hand-off")

	/** Makes a post and the run's end atomic against each other, as in `RoutingHandOff` (kotlin-tech-lead F3). */
	private val lock = Any()

	override val isRunEnded: Boolean get() = endedRun.ended

	override val refusedPosts: Long get() = endedRun.count

	override fun endRun() {
		synchronized(lock) { endedRun.end() }
	}

	/**
	 * Driver thread: hands [decisions] over, each by [author] for [reason]. Never blocks; accepts until the run has
	 * ended, then refuses (returns `false`), counts and logs the post and registers nothing.
	 */
	override fun postAll(
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String
	): Boolean {
		if (decisions.isEmpty()) return true
		synchronized(lock) {
			if (endedRun.ended) {
				endedRun.refuse(decisions.size, author)
				return false
			}
			correlationMap?.register(decisions, author, reason)
			pending.addAll(decisions)
		}
		return true
	}

	/**
	 * The number of decisions handed over and not drained yet: a best-effort figure for monitoring and tests (Issue
	 * #1620 kept the one figure of the removed queue that its tests read). It may lag a concurrent post or drain.
	 */
	fun approximateSize(): Int = pending.size

	override fun drain(): List<HighLevelCommand> {
		val taken = mutableListOf<HighLevelCommand>()
		var next = pending.poll()
		while (next != null) {
			taken += next
			next = pending.poll()
		}
		return taken
	}
}

/**
 * The decision channel of an arm with a routed pipeline (Issue #1620): its driver hands every cycle to the routing
 * hand-off (`AgentLoopDriver`'s `cycleHandOff`) and its applier drains the routed low-level queue, so nothing is ever
 * posted here and a drain is always empty. A non-empty post is a wiring defect and throws.
 *
 * It takes the place of the never-posted `ActuatorCommandQueue` the wiring gave such an arm before #1620.
 *
 * @since Issue #1620 (Goal 9B SP6.6)
 */
object NoDecisionChannel : DecisionChannel {
	override fun postAll(
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String
	): Boolean {
		check(decisions.isEmpty()) {
			"A routed arm hands its cycles to the routing hand-off; ${decisions.size} decision(s) by $author " +
				"were posted to its decision channel"
		}
		return true
	}

	override fun drain(): List<HighLevelCommand> = emptyList()
}
