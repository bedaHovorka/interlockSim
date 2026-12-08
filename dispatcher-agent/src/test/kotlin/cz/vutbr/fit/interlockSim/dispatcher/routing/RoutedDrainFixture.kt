/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): hand-posted routed batches drained by a real applier, with no routing thread.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The routed drain of a [DispatchDecisionApplier] fed by hand: the test posts low-level batches straight to the
 * pipeline's queue, each command registered with its parent decision first (as the routing thread does), and
 * [drain] runs the applier's control step at the next tick. The pipeline is never started; no thread is involved.
 */
class RoutedDrainFixture {
	/** The tick the drain runs at; N of every posted batch is one tick before it. */
	var tick: Long = 1L
		private set

	val pipeline = RoutedPipeline(snapshotSource = { DispatchLoopSnapshot.EMPTY.copy(tick = tick) })

	/** Every action outcome the applier reported. */
	val actionOutcomes: MutableList<ActionOutcome> = CopyOnWriteArrayList()

	private var ids = 0L

	/** A routed parent of [decision] by the LLM, with [reason] (its action outcomes carry it). */
	fun parent(
		decision: DispatchDecision,
		reason: String = ""
	): RoutedDecision =
		RoutedDecision(decision, CommandCorrelationMap.CommandAndTick(CommandId(++ids), 0L, ActionAuthor.LLM, reason))

	/** Posts one batch of [commands], each with its parent, translated at the current tick. */
	fun post(vararg commands: Pair<LowLevelCommand, RoutedDecision>) {
		commands.forEach { (command, parent) -> pipeline.ledger.register(command, parent) }
		val batch = LowLevelBatch(cycleId = 1L, observedTick = tick, snapshotTick = tick, commands.map { it.first })
		pipeline.queue.post(batch)
	}

	/** Advances [steps] ticks (one by default) and drains at the last through [applier]'s control step. */
	fun drain(
		applier: DispatchDecisionApplier,
		steps: Int = 1
	) {
		tick += steps
		applier.onControlStep()
	}

	/** The stamps' results, in drain order. */
	fun results() = pipeline.stamps.stamps().map { it.result }

	/** The published snapshot, for the applier. */
	fun published(): DispatchLoopSnapshot = DispatchLoopSnapshot.EMPTY.copy(tick = tick)
}
