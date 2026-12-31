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
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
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

	val pipeline =
		RoutedPipeline(snapshotSource = { DispatchLoopSnapshot.EMPTY.copy(tick = tick) }, routeTable = RouteTable.EMPTY)

	/** Every action outcome the applier reported. */
	val actionOutcomes: MutableList<ActionOutcome> = CopyOnWriteArrayList()

	private var ids = 0L

	/** A routed parent of [decision] by [author] (the LLM by default), with [reason] (its action outcomes carry it). */
	fun parent(
		decision: HighLevelCommand,
		reason: String = "",
		author: ActionAuthor = ActionAuthor.LLM
	): RoutedDecision =
		RoutedDecision(decision, CommandCorrelationMap.CommandAndTick(CommandId(++ids), 0L, author, reason))

	/** Posts one batch of [commands], each with its parent, translated at the current tick. */
	fun post(vararg commands: Pair<LowLevelCommand, RoutedDecision>) {
		commands.forEach { (command, parent) -> pipeline.ledger.register(command, parent) }
		val batch = LowLevelBatch(cycleId = 1L, observedTick = tick, snapshotTick = tick, commands.map { it.first })
		pipeline.queue.post(batch)
	}

	/** A relaxed actuator whose `requestRoute(train, from, to)` is granted ([RouteRequestResult.Reserved]). */
	fun grantedRouteActuator(
		train: String = "T1",
		from: String = "A",
		to: String = "B",
		blocks: Int = 2
	): NetworkActuatorPort =
		mockk(relaxed = true) {
			every { requestRoute(train, from, to) } returns RouteRequestResult.Reserved(train, blocks)
		}

	/**
	 * Builds the [DispatchDecisionApplier] this fixture's pipeline and snapshot serve (Issue #1572 review: the
	 * routed arrangement lives here once, not once per test); the sinks stay recordable.
	 */
	fun routedApplier(
		actuator: NetworkActuatorPort = grantedRouteActuator(),
		outcomeSink: AppliedOutcomeChannel = AppliedOutcomeChannel(),
		actionOutcomesSink: MutableCollection<ActionOutcome>? = actionOutcomes,
		onFailedReservation: ((String, RouteRequestResult) -> Unit)? = null,
		onBlockTransition: (String) -> Unit = {}
	): DispatchDecisionApplier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = actuator,
			onApproveTrain = admitting(),
			onBlockTransition = onBlockTransition,
			onFailedReservation = onFailedReservation ?: { _, _ -> },
			outcomeSink = outcomeSink,
			actionOutcomeSink = actionOutcomesSink?.let { sink -> { outcome: ActionOutcome -> sink += outcome } },
			snapshotSource = ::published,
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)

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
