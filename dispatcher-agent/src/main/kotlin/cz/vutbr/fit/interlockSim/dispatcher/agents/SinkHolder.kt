/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Mutable holder for the active [EmittedActionSink], shared across all actuator tools in one
 * agent instance (SP2c.6, Issue #829).
 *
 * ## Why a holder?
 *
 * All four actuator tools are constructed once and reused across ticks. The sink they delegate to
 * must change per-tick (list-collecting during a tick, [EmittedActionSink.NO_OP] otherwise).
 * Rather than rebuilding the tools on every tick, the tools hold a reference to a [SinkHolder]
 * and call [emit] at execution time. The tick controller swaps [current] atomically before
 * running the agent, then resets it after.
 *
 * ## Per-cycle emission counter (the double-dispatch guard)
 *
 * [emit] delegates to [current] and increments an [emissionCount]. [resetCycleEmissionCount] is
 * called immediately before an LLM cycle and [actedThisCycle] immediately after: a non-zero count
 * means the LLM acted via its actuator tools during the cycle (the tool calls already posted the
 * decisions to the queue through [current]), so a downstream planner must **not** also run its
 * rule-based fallback — doing so would double-dispatch the same cycle's decisions to the same
 * queue. Counting a [DispatchAction.NoOp] emission as "acted" is correct: `no_op` is a deliberate
 * decision (the LLM chose to do nothing), so the fallback must not run on top of it (SP2c.19).
 *
 * This counter is the SP2c.6 replacement for the per-cycle actuator-post counter that used to live
 * on the old `ActuatorCommandQueue` (`resetCycleActuatorCount` /
 * `actedViaToolsThisCycle`, deleted in #829; the queue itself was removed by #1620). It counts [emit]
 * **calls**, not queue **contents**,
 * so it is immune to the kDisco sim thread draining the queue between the two samples — the
 * false-negative window a queue-content delta could not close under the decoupled driver/sim
 * threading model.
 *
 * ## Per-cycle action cap (Issue #847, SP2c.24)
 *
 * [maxActionsPerTick] is §5.5's "0–3 actions per step" made real on the live path. Before #847 the
 * limit existed only inside [cz.vutbr.fit.interlockSim.dispatcher.ActionValidator], which is
 * constructed solely by tests, so `maxActionsPerTick` was written into every run JSON as the `-1`
 * "not applicable" sentinel and the model could emit an unbounded number of actions per cycle.
 *
 * The semantics deliberately mirror [cz.vutbr.fit.interlockSim.dispatcher.ActionValidator.validateBatch]:
 * only **non-NoOp** emissions count against the cap, because `no_op` is a first-class decision (C6)
 * and capping it would make "do nothing" fail on a busy tick. [tryEmit] refuses past the cap and
 * the calling tool returns [cz.vutbr.fit.interlockSim.dispatcher.RejectionCode.ACTION_LIMIT_EXCEEDED],
 * which the existing [RejectionRecordingTool] decorator already feeds to the run recorder — so the
 * cap shows up in `rejectionsByCode` with no new plumbing and without altering the four-tool
 * surface.
 *
 * ## Thread safety
 *
 * [current] is `@Volatile` — a single write from the tick controller is immediately visible to
 * the agent driver thread that reads it inside tool `execute()`. [emissionCount] and
 * [actionCount] are [AtomicInteger]s for the same cross-thread visibility; only the driver thread
 * mutates them during a cycle, but the planner reads them after the cycle from a potentially
 * different context. The per-cycle cap in [tryEmit] is enforced with a `compareAndSet` loop on
 * [actionCount], so the check-then-increment is atomic and the cap holds even if a future change
 * allows concurrent tool execution.
 *
 * @param initial Initial sink, defaults to [EmittedActionSink.NO_OP].
 * @param maxActionsPerTick Maximum non-NoOp emissions accepted per cycle. Defaults to
 *   [cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig.DEFAULT_MAX_ACTIONS_PER_TICK].
 *
 * @since Issue #829 (SP2c.6 — Goal 10); per-cycle cap added in Issue #847 (SP2c.24)
 */
class SinkHolder(
	initial: EmittedActionSink = EmittedActionSink.NO_OP,
	val maxActionsPerTick: Int = DispatcherRunConfig.DEFAULT_MAX_ACTIONS_PER_TICK
) {
	init {
		require(maxActionsPerTick >= 1) { "maxActionsPerTick must be >= 1, was $maxActionsPerTick" }
	}

	@Volatile
	var current: EmittedActionSink = initial

	/**
	 * Where a V2 tool's [HighLevelCommand] goes (Issue #1588): the LLM arm's high-level hand-off, installed by
	 * `KoogAgentFactory` next to [current]. The hand-off carries the command as it is; no [DispatchAction] stands
	 * for it.
	 */
	@Volatile
	var commandSink: (HighLevelCommand) -> Boolean = { true }

	/**
	 * The cycle an emergency a V2 tool posts belongs to (Issue #1639 review; ADR part 1 §4): the LLM arm's hand-off
	 * ([cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff.claimEmergencyCycle]), installed by
	 * `KoogAgentFactory` next to [commandSink]. `null` with no hand-off or no cycle in progress; the tool then stamps
	 * the snapshot it read.
	 */
	@Volatile
	var emergencyCycleSource: () -> EmergencyCycle? = { null }

	/**
	 * Whether the run of the arm's hand-off has ended (Issue #1639 review): an emergency post is then refused like a
	 * refused [commandSink] post. Installed by `KoogAgentFactory` next to [commandSink]; `false` with no hand-off.
	 */
	@Volatile
	var runEnded: () -> Boolean = { false }

	/** V2 commands emitted this cycle, in emission order (Issue #1588); cleared by [resetCycleEmissionCount]. */
	private val commandsThisCycle = CopyOnWriteArrayList<HighLevelCommand>()

	/** Emergency commands posted this cycle (KTL B2); cleared by [resetCycleEmissionCount]. */
	private val emergenciesThisCycle = CopyOnWriteArrayList<HighLevelCommand>()

	private val emissionCount = AtomicInteger(0)

	/** Actions the per-cycle cap refused this cycle (Issue #1639); cleared by [resetCycleEmissionCount]. */
	private val capRefusals = AtomicInteger(0)

	/** Non-NoOp emissions accepted so far this cycle; the quantity [maxActionsPerTick] bounds. */
	private val actionCount = AtomicInteger(0)

	/**
	 * Actions emitted this cycle, in emission order — the source for [CycleHistory] (Issue #847).
	 *
	 * The emission counters cannot serve that purpose: they are integers, and the history block
	 * has to name what was done, not how much. Bounded by [maxActionsPerTick] plus any NoOps, so
	 * it cannot grow without limit within a cycle, and it is cleared by [resetCycleEmissionCount].
	 */
	private val emittedThisCycle = CopyOnWriteArrayList<DispatchAction>()

	/**
	 * Delegates [action] to [current] and records that an emission happened this cycle.
	 *
	 * Actuator tools call this (not `current.emit(...)`) so the per-cycle counter is maintained
	 * regardless of which sink is currently installed.
	 *
	 * Prefer [tryEmit], which additionally enforces [maxActionsPerTick]. This method remains for
	 * callers that must emit unconditionally.
	 */
	fun emit(action: DispatchAction) {
		if (action !is DispatchAction.NoOp) {
			actionCount.incrementAndGet()
		}
		emitInternal(action)
	}

	/**
	 * Sink delegation + cycle bookkeeping without the [actionCount] increment, so [tryEmit] can
	 * reserve its cap slot via CAS *before* emitting and then delegate without double-counting.
	 */
	private fun emitInternal(action: DispatchAction) {
		current.emit(action)
		emissionCount.incrementAndGet()
		emittedThisCycle.add(action)
	}

	/**
	 * Emits [action] unless it would exceed [maxActionsPerTick].
	 *
	 * The cap check and the [actionCount] increment are one atomic CAS step: a non-NoOp action
	 * reserves its slot with `compareAndSet` before delegating, so two concurrent emitters cannot
	 * both pass the cap. Under the current single-driver-thread model this is uncontended, but the
	 * holder's fields are atomic/`@Volatile` for cross-thread visibility, so the cap is enforced
	 * against the same visibility contract rather than relying on a single-writer assumption.
	 *
	 * @return `true` if the action was emitted, `false` if the per-cycle cap refused it. A
	 *   [DispatchAction.NoOp] is always emitted and never counts against the cap.
	 */
	fun tryEmit(action: DispatchAction): Boolean {
		if (action is DispatchAction.NoOp) {
			emitInternal(action)
			return true
		}
		while (true) {
			val currentCount = actionCount.get()
			if (currentCount >= maxActionsPerTick) {
				capRefusals.incrementAndGet()
				return false
			}
			if (actionCount.compareAndSet(currentCount, currentCount + 1)) {
				emitInternal(action)
				return true
			}
		}
	}

	/**
	 * What the last [emitCommand] (or [tryEmitCommand]) of this holder gave, so a caller of the Boolean
	 * [tryEmitCommand] can tell a cap refusal from a refused hand-off; `null` before the first command and after
	 * [resetCycleEmissionCount]. Read it on the thread that emitted, right after the call (the driver thread).
	 */
	@Volatile
	var lastCommandEmission: CommandEmission? = null
		private set

	/**
	 * Emits the V2 [command] to [commandSink] unless it would exceed [maxActionsPerTick] (Issue #1588): [emitCommand]
	 * as a Boolean.
	 *
	 * @return `true` if the command was emitted, `false` if it was not, for any reason (the per-cycle cap, or a
	 *   [commandSink] that refused it); [lastCommandEmission] says which
	 */
	fun tryEmitCommand(command: HighLevelCommand): Boolean = emitCommand(command) == CommandEmission.EMITTED

	/**
	 * Emits the V2 [command] to [commandSink] unless it would exceed [maxActionsPerTick] (Issue #1588). It shares the
	 * cap and the counters with [tryEmit]: a `renew_route` counts against the cap like every other action (open
	 * point of #1588, recommendation recorded in its PR); a [HighLevelCommand.NoOp] never does. A command the sink
	 * refuses (the hand-off of an ended run) gives its cap slot back and is not recorded as emitted.
	 *
	 * @return [CommandEmission.EMITTED], [CommandEmission.CAP_EXCEEDED] when the per-cycle cap refused the command,
	 *   or [CommandEmission.NOT_HANDED_OVER] when [commandSink] refused it; also kept in [lastCommandEmission]
	 */
	fun emitCommand(command: HighLevelCommand): CommandEmission =
		emitCommandOnce(command).also { lastCommandEmission = it }

	private fun emitCommandOnce(command: HighLevelCommand): CommandEmission {
		val counted = command !is HighLevelCommand.NoOp
		if (counted) {
			while (true) {
				val currentCount = actionCount.get()
				if (currentCount >= maxActionsPerTick) {
					capRefusals.incrementAndGet()
					return CommandEmission.CAP_EXCEEDED
				}
				if (actionCount.compareAndSet(currentCount, currentCount + 1)) break
			}
		}
		if (!commandSink(command)) {
			if (counted) actionCount.decrementAndGet()
			return CommandEmission.NOT_HANDED_OVER
		}
		emissionCount.incrementAndGet()
		commandsThisCycle.add(command)
		return CommandEmission.EMITTED
	}

	/**
	 * Records an emergency command a V2 tool posted to the emergency channel this cycle (`cancel_route` with
	 * `emergency`, KTL B2): outside the per-cycle cap and the emission count, only for the cycle history.
	 */
	fun recordEmergency(command: HighLevelCommand) {
		emergenciesThisCycle.add(command)
	}

	/** The emergency commands recorded since the last [resetCycleEmissionCount], in posting order (KTL B2). */
	fun emergenciesThisCycle(): List<HighLevelCommand> = emergenciesThisCycle.toList()

	/** V2 commands emitted since the last [resetCycleEmissionCount], in emission order (Issue #1588). */
	fun emittedCommandsThisCycle(): List<HighLevelCommand> = commandsThisCycle.toList()

	/** The `renew_route` commands emitted since the last [resetCycleEmissionCount] (Issue #1639). */
	fun renewalsThisCycle(): Int = commandsThisCycle.count { it is HighLevelCommand.RenewRoute }

	/** Whether the per-cycle cap refused an action since the last [resetCycleEmissionCount] (Issue #1639). */
	fun capRefusedThisCycle(): Boolean = capRefusals.get() > 0

	/** `true` iff [emit] was called at least once since the last [resetCycleEmissionCount]. */
	fun actedThisCycle(): Boolean = emissionCount.get() > 0

	/** Non-NoOp actions emitted since the last [resetCycleEmissionCount]. */
	fun actionsThisCycle(): Int = actionCount.get()

	/** Actions emitted since the last [resetCycleEmissionCount], in emission order. */
	fun emittedActionsThisCycle(): List<DispatchAction> = emittedThisCycle.toList()

	/** Zeroes the per-cycle emission counters. Call immediately before an LLM cycle runs. */
	fun resetCycleEmissionCount() {
		emissionCount.set(0)
		actionCount.set(0)
		emittedThisCycle.clear()
		commandsThisCycle.clear()
		lastCommandEmission = null
		emergenciesThisCycle.clear()
		capRefusals.set(0)
	}
}

/** What became of a V2 command offered to [SinkHolder.tryEmitCommand] (Issue #1588). */
enum class CommandEmission {
	/** Handed to the command sink and counted this cycle. */
	EMITTED,

	/** Refused: this cycle's action cap is spent. */
	CAP_EXCEEDED,

	/** Refused by the command sink: the hand-off's run has ended, so the command goes nowhere. */
	NOT_HANDED_OVER
}
