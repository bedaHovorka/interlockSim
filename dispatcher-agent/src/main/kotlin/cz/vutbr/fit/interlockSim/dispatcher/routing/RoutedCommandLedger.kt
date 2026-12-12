/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The parent of each routed low-level command (Issue #1481): which [RoutedDecision] it was translated from, so
 * the simulation thread reports its outcome with the decision's author, reason and id at the drain.
 *
 * - The routing thread [register]s every command of a batch **before** it posts the batch, so the drain never
 *   meets a command without its parent (the register-before-publish rule of `ActuatorCommandQueue`).
 * - The simulation thread [take]s the parent at the drain; a command is keyed by identity, as the low-level
 *   queue keeps the command instances it was given.
 * - A decision the translator refused at N has no command to drain; the routing thread [refuse]s it and the
 *   simulation thread reports it at the next drain ([drainRefusals]).
 * - Each parent's number of registered commands ([partsOf], Issue #1572) tells the drain whether the parent has
 *   several parts, which are reported once for the parent; the drain [forgetParts] when it has reported it.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutedCommandLedger {
	private val parents: MutableMap<LowLevelCommand, RoutedDecision> = Collections.synchronizedMap(IdentityHashMap())
	private val parts: MutableMap<RoutedDecision, Int> = Collections.synchronizedMap(IdentityHashMap())
	private val refusals = ConcurrentLinkedQueue<RoutedRefusal>()

	/** Routing thread: [command] was translated from [parent]. */
	fun register(
		command: LowLevelCommand,
		parent: RoutedDecision
	) {
		parents[command] = parent
		parts.merge(parent, 1, Int::plus)
	}

	/** The number of commands registered for [parent] (Issue #1572); 0 once forgotten or never registered. */
	fun partsOf(parent: RoutedDecision): Int = parts[parent] ?: 0

	/** Simulation thread, once [parent] was reported; or the routing thread, for a parent it takes back unposted. */
	fun forgetParts(parent: RoutedDecision) {
		parts.remove(parent)
	}

	/** Simulation thread: the parent of [command], removed; `null` when it was taken already. */
	fun take(command: LowLevelCommand): RoutedDecision? = parents.remove(command)

	/**
	 * Routing thread: [parent], a decision of cycle [cycleId], was refused at N with [denial] and
	 * translated to nothing.
	 */
	fun refuse(
		parent: RoutedDecision,
		denial: Denial,
		cycleId: Long
	) {
		refusals.add(RoutedRefusal(parent, denial, cycleId))
	}

	/** Simulation thread: every refusal recorded since the last call, in recording order. */
	fun drainRefusals(): List<RoutedRefusal> {
		val drained = mutableListOf<RoutedRefusal>()
		var next = refusals.poll()
		while (next != null) {
			drained += next
			next = refusals.poll()
		}
		return drained
	}

	/** The number of commands posted and not drained yet; a hint only. */
	fun pendingCommands(): Int = parents.size

	/** The number of refusals recorded and not drained yet; a hint only. */
	fun pendingRefusals(): Int = refusals.size
}

/**
 * A decision the translator refused at N: [parent] and its [denial], with the [cycleId] of its batch (Issue #1572: the
 * cycle counters count the cycle).
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
data class RoutedRefusal(
	val parent: RoutedDecision,
	val denial: Denial,
	val cycleId: Long
)
