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

import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.ports.RouteTable

/**
 * The off-thread command path of the LLM arm (Issue #1481; command-model ADR part 1 §1-§2), one per run:
 *
 * dispatcher thread → [handOff] → routing thread ([routingThread], the translator) → [queue] → the drain on the
 * simulation thread (`DispatchDecisionApplier` with `routed` set), which stamps every command into [stamps].
 *
 * The control arms (rule-based, `*Sync`, `:fast-sim`, the CI twins) do not use it: they keep the inline
 * translator and today's timing.
 *
 * Lifecycle: [start] before the dispatcher's first cycle and [close] after its last (`ExampleRegistry` brackets
 * the driver loop with them).
 *
 * @param snapshotSource the latest published planning snapshot
 * @param routeTable the #1471 route table the translator reads; only V2 commands read it
 * @param handOff the high-level hand-off; in production the context's scoped one, which the actuator tools post to
 * @param hooks test seams of the routing thread
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutedPipeline(
	snapshotSource: PlanningSnapshotSource,
	routeTable: RouteTable = RouteTable.EMPTY,
	/** The high-level hand-off the dispatcher thread posts to. */
	val handOff: RoutingHandOff = RoutingHandOff(),
	hooks: RoutingThreadHooks = RoutingThreadHooks.NONE
) {
	/** The parents of the routed commands. */
	val ledger = RoutedCommandLedger()

	/** The low-level queue the routing thread posts to and the simulation thread drains. */
	val queue = LowLevelCommandQueue()

	/** The per-command stamps (seq, cycle id, O, N, D), in memory. */
	val stamps = CommandStampLog()

	/** The routing thread. */
	val routingThread = RoutingThread(handOff, snapshotSource, routeTable, queue, ledger, hooks)

	/** Starts the routing thread. */
	fun start() = routingThread.start()

	/** Stops the routing thread. */
	fun close() = routingThread.close()
}
