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
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * The routing state of one run of the LLM arm (Issue #1481): the parent ledger, the low-level queue, the stamps
 * and the routing thread, which opened its own run on the hand-off. Nothing of it outlives its run: a batch
 * handed over or posted after the run's last drain is never reported, and its ledger entry stays with the run.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutingRun internal constructor(
	snapshotSource: PlanningSnapshotSource,
	routeTable: RouteTable,
	handOff: RoutingHandOff,
	hooks: RoutingThreadHooks
) {
	/** The parents of the routed commands. */
	val ledger = RoutedCommandLedger()

	/** The low-level queue the routing thread posts to and the simulation thread drains. */
	val queue = LowLevelCommandQueue()

	/** The per-command stamps (seq, cycle id, O, N, D), in memory. */
	val stamps = CommandStampLog()

	/** The routing thread. */
	val routingThread = RoutingThread(handOff, snapshotSource, routeTable, queue, ledger, hooks)
}

/**
 * The off-thread command path of the LLM arm (Issue #1481; command-model ADR part 1 §1-§2), one per context, with
 * its state per run:
 *
 * dispatcher thread → [handOff] → routing thread ([routingThread], the translator) → [queue] → the drain on the
 * simulation thread (`DispatchDecisionApplier` with `routed` set), which stamps every command into [stamps].
 *
 * The control arms (rule-based, `*Sync`, `:fast-sim`, the CI twins) do not use it: they keep the inline
 * translator and today's timing.
 *
 * **Per run.** A context can run more than once (a GUI Stop and Start). The pipeline lives as long as the context,
 * because the applier, the driver and the actuator tools captured it or its hand-off, but every run gets fresh
 * routing state ([RoutingRun]): a new routing thread, a new run on the hand-off (collected emissions, pending
 * batches and the cycle and command counters of the run before are dropped), a new low-level queue, ledger and
 * stamp log. So nothing of one run can commit in, or be stamped into, the next. [current] is the run in progress
 * or the last one; before the first [start] it is the first run's, not started yet.
 *
 * Lifecycle: [start] before the dispatcher's first cycle and [close] after its last, once per run
 * ([withRoutingThread] brackets the driver loop with them).
 *
 * @param snapshotSource the latest published planning snapshot
 * @param routeTable the #1471 route table the translator reads; only V2 commands read it
 * @param handOff the high-level hand-off; in production the context's scoped one, which the actuator tools post to
 * @param hooks test seams of the routing thread
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutedPipeline(
	private val snapshotSource: PlanningSnapshotSource,
	private val routeTable: RouteTable = RouteTable.EMPTY,
	/** The high-level hand-off the dispatcher thread posts to. */
	val handOff: RoutingHandOff = RoutingHandOff(),
	private val hooks: RoutingThreadHooks = RoutingThreadHooks.NONE
) {
	private val lock = Any()
	private var started = false

	/** The routing state of the run in progress, or of the last run. */
	@Volatile
	var current: RoutingRun = newRun()
		private set

	/** The parents of the current run's routed commands. */
	val ledger: RoutedCommandLedger get() = current.ledger

	/** The current run's low-level queue. */
	val queue: LowLevelCommandQueue get() = current.queue

	/** The current run's stamps. */
	val stamps: CommandStampLog get() = current.stamps

	/** The current run's routing thread. */
	val routingThread: RoutingThread get() = current.routingThread

	private fun newRun(): RoutingRun = RoutingRun(snapshotSource, routeTable, handOff, hooks)

	/**
	 * Starts a run and returns its state: its routing thread starts. The first run uses the state built with the
	 * pipeline; every later run first replaces it with fresh state, after closing the run before if it is still
	 * running. Close the returned run, not [current], when the run ends: a driver thread of an earlier run that
	 * ends late must not close the routing thread of the run that replaced it.
	 */
	fun start(): RoutingRun =
		synchronized(lock) {
			if (started) {
				current.routingThread.close()
				current = newRun()
			}
			started = true
			current.also { it.routingThread.start() }
		}

	/** Stops the current run's routing thread. */
	fun close() = current.routingThread.close()
}

private val logger = KotlinLogging.logger {}

/**
 * [driverAction] bracketed by a run of the routing thread of [routed] (Issue #1481): [RoutedPipeline.start] before
 * the dispatcher's first cycle and that run's routing thread closed after its last, on the driver thread, once per
 * run, so a second run on the same context starts with fresh routing state and a late end of the first never
 * stops the second's routing thread. A failure to start is logged at ERROR and
 * rethrown, never silent (the driver thread has no uncaught-exception handler, Issue #847 R4-2). [driverAction]
 * itself without [routed].
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
fun withRoutingThread(
	routed: RoutedPipeline?,
	driverAction: suspend () -> Unit
): suspend () -> Unit {
	if (routed == null) return driverAction
	return {
		val run =
			try {
				routed.start()
			} catch (e: Exception) {
				logger.error(e) { "The LLM arm's routing thread failed to start: this run has no dispatcher" }
				routed.close()
				throw e
			}
		try {
			driverAction()
		} finally {
			run.routingThread.close()
		}
	}
}
