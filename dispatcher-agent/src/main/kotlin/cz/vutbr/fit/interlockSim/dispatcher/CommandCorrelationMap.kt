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
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Monotonic, opaque identifier issued at queue-post time for every [HighLevelCommand]
 * that is registered here ([register]; a rule-based arm's [DirectDecisionHandOff] posts register them), and at the
 * drain for the outcome line of an emergency cancel that posted with no parent ([issue]; the id arrives minted by
 * the run's hand-off counter, [RoutingHandOff.nextId]; Issue #1728).
 *
 * The value is an ever-increasing [Long] per [CommandCorrelationMap] instance (one per
 * simulation context). Inline so it carries no heap allocation overhead on the
 * driver-thread hot path.
 *
 * @since Issue #840 (SP2c.17 — correlated async outcome channel)
 */
@JvmInline
value class CommandId(
	val value: Long
)

/**
 * Identity-keyed side map that correlates a [HighLevelCommand] instance (posted by the
 * driver thread) with the [CommandId] and tick index assigned at post time, so the sim
 * thread can attribute the applied outcome back to the originating agent cycle.
 *
 * ## Why identity, not `equals`
 *
 * [HighLevelCommand] subtypes are Kotlin data classes. Two equal-valued instances posted
 * in different ticks would share a `HashMap` entry if keyed by `equals`, causing
 * tick N+1's route request to overwrite tick N's entry and make one of them
 * unattributable. [IdentityHashMap] keys on JVM object reference (`===`), so each
 * posted instance gets its own slot regardless of its field values.
 *
 * ## Threading contract
 *
 * - [register] is called on the **driver thread** from [DirectDecisionHandOff.postAll].
 * - [correlate] is called on the **kDisco simulation thread** from
 *   [DispatchDecisionApplier.onControlStep] before applying each drained decision.
 * - [issue] is called on the **kDisco simulation thread** at the routed drain's emergency commit
 *   ([DispatchDecisionApplier.reportEmergency]); the id arrives minted by the run's hand-off counter
 *   ([RoutingHandOff.nextId]), and no entry is registered for it.
 * - The cycle a registration is stamped with is read from [cycles], the context's correlation-cycle clock, which
 *   the **driver thread** advances ([CorrelationCycleCounter.advance], called by
 *   [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter]; Issue #1620).
 *
 * The underlying [IdentityHashMap] is wrapped in [Collections.synchronizedMap] so
 * driver-thread writes are visible to sim-thread reads even in the absence of a
 * happens-before between the two threads stronger than the `ConcurrentLinkedQueue`
 * visibility guarantee of [DirectDecisionHandOff.postAll]/[DirectDecisionHandOff.drain].
 *
 * @param cycles the correlation-cycle clock of the context (Issue #1620); a map built alone gets its own
 * @since Issue #840 (SP2c.17 — correlated async outcome channel)
 */
class CommandCorrelationMap(
	private val cycles: CorrelationCycleCounter = CorrelationCycleCounter()
) {
	private val idCounter: AtomicLong = AtomicLong(0L)
	private val _unattributedApplies: AtomicLong = AtomicLong(0L)

	// IdentityHashMap: reference-equality keying prevents equal-valued instances from
	// colliding. Synchronised for driver-thread register / sim-thread correlate access.
	private val map: MutableMap<HighLevelCommand, CommandAndTick> =
		Collections.synchronizedMap(IdentityHashMap())

	/**
	 * A [CommandId] paired with the [tickIndex] at which the command was queued, plus the
	 * [author] and [reason] of the decision that produced it (SP2c.20, Issue #843).
	 *
	 * [author] has no default (Issue #1477): every registration names who posted the command, so
	 * an unknown actor is never credited to [ActionAuthor.LLM].
	 *
	 * The tick index is the current cycle of the map's [CorrelationCycleCounter] at registration time, advanced by
	 * [CorrelationCycleCounter.advance] via [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter].
	 */
	data class CommandAndTick(
		val id: CommandId,
		val tickIndex: Long,
		/** Attribution author for this command; required (Issue #1477). */
		val author: ActionAuthor,
		/** Human-readable reason from the decision-maker. Defaults to empty string. */
		val reason: String = ""
	)

	/**
	 * Total number of apply-time lookups that found no registered entry.
	 *
	 * Non-zero in a correctly-wired system only if an outcome arrived for a decision
	 * that was posted without a [CommandCorrelationMap] attached to the queue, or after
	 * the entry was already evicted (should not happen in normal operation).
	 */
	val unattributedApplies: Long get() = _unattributedApplies.get()

	/**
	 * Advances the map's [CorrelationCycleCounter] so every decision posted in the next cycle receives a tick
	 * index one higher than the previous cycle's decisions.
	 */
	fun newCycle() {
		cycles.advance()
	}

	/**
	 * The tick index that [register] stamps on decisions posted now: the cycle counter's current
	 * value. Lets a planner name the cycle it is reporting, so an outcome correlated later can be
	 * traced back to it (Issue #1365).
	 */
	fun currentCycle(): Long = cycles.current()

	/**
	 * Issues a fresh [CommandId] for each decision in [decisions] and registers the
	 * pair `(identity → CommandAndTick(id, currentCycleIndex, author, reason))` in the map.
	 *
	 * Called on the **driver thread** from [DirectDecisionHandOff.postAll].
	 *
	 * [author] is required (Issue #1477); [reason] defaults to `""`.
	 */
	fun register(
		decisions: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String = ""
	) {
		val tick = cycles.current()
		for (decision in decisions) {
			map[decision] = CommandAndTick(CommandId(idCounter.incrementAndGet()), tick, author, reason)
		}
	}

	/**
	 * Stamps the given [id] with the current cycle for a command that has no registered decision: an emergency
	 * cancel posted straight to the emergency channel, whose outcome line the next cycle message shows (Issue
	 * #1728). The id is minted by the run's hand-off counter ([RoutingHandOff.nextId]), never here: the map's own
	 * counter stays the inline arm's [register] path, so one source numbers each family. The stamp is never
	 * registered in the map and never looked up. Called on the simulation thread at the drain.
	 */
	fun issue(
		author: ActionAuthor,
		id: CommandId
	): CommandAndTick = CommandAndTick(id, cycles.current(), author)

	/**
	 * Looks up [decision] by reference identity, evicts the entry, and returns the
	 * [CommandAndTick] that was registered at post time.
	 *
	 * Returns `null` and increments [unattributedApplies] when no entry is found —
	 * a silently dropped outcome is how this class of bug hides, so the counter is
	 * surfaced rather than swallowed.
	 *
	 * Called on the **kDisco simulation thread** from [DispatchDecisionApplier].
	 */
	fun correlate(decision: HighLevelCommand): CommandAndTick? {
		val result = map.remove(decision)
		if (result == null) {
			_unattributedApplies.incrementAndGet()
		}
		return result
	}

	/** Current number of registered-but-not-yet-correlated entries (diagnostics/tests only). */
	fun size(): Int = map.size
}
