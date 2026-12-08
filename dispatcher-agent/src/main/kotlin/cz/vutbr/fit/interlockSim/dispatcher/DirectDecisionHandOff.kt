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
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Where an applier takes the decisions it carries out at the control step: the old [ActuatorCommandQueue] (the
 * `DispatchTickLoop` family until #1440) or the [DirectDecisionHandOff] of a rule-based arm.
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
fun interface DecisionSource {
	/** Every decision handed over and not taken yet, in hand-over order. Simulation thread only. */
	fun drain(): List<DispatchDecision>
}

/**
 * Both ends of a decision hand-over: what a driver posts to and an applier drains. The [ActuatorCommandQueue] and
 * the [DirectDecisionHandOff] are both.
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
 * inline. It replaces the `ActuatorCommandQueue` on these arms, so the queue's only producer left in a run is the
 * `DispatchTickLoop` family (#1440).
 *
 * Each decision is registered in [correlationMap] before it is published, the same register-before-publish rule
 * the queue has, so the applier correlates it to its author, reason and cycle exactly as before. It has no
 * capacity limit: the barrier hands over one cycle per control step, and the queue's limit was never reached.
 *
 * @param correlationMap the context's correlation map, or `null` for none
 * @since Issue #1483 (Goal 9B SP5.10)
 */
class DirectDecisionHandOff(
	private val correlationMap: CommandCorrelationMap? = null
) : DecisionChannel {
	private val pending = ConcurrentLinkedQueue<DispatchDecision>()

	/** Driver thread: hands [decisions] over, each by [author] for [reason]. Never blocks; always accepts. */
	override fun postAll(
		decisions: List<DispatchDecision>,
		author: ActionAuthor,
		reason: String
	): Boolean {
		if (decisions.isEmpty()) return true
		correlationMap?.register(decisions, author, reason)
		pending.addAll(decisions)
		return true
	}

	override fun drain(): List<DispatchDecision> {
		val taken = mutableListOf<DispatchDecision>()
		var next = pending.poll()
		while (next != null) {
			taken += next
			next = pending.poll()
		}
		return taken
	}
}
