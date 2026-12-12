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
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The routing state of one run of the LLM arm (Issue #1481): the parent ledger, the low-level queue, the stamps
 * and the routing thread, which opened its own run on the hand-off. Nothing of it outlives its run: once the run
 * is [closed], the applier's control step skips it entirely (no refusal reported, no batch drained, nothing
 * stamped), so a batch handed over or posted after the run's last drain is never reported, and its ledger entry
 * stays with the run.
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

	/**
	 * Whether the run is over: set before its routing thread is stopped, never cleared. The simulation thread
	 * reads it at every control step and skips a closed run's drain. A run never started is not closed.
	 */
	@Volatile
	var closed: Boolean = false
		private set

	/** Whether a [close] has counted and logged the abandoned work already; only the first one does. */
	private val counted = AtomicBoolean(false)

	/**
	 * The cycles of the run not drained (ADR part 1 §3.2; Issue #1482, fix round 1): handed over and not yet
	 * posted, the batch in the routing thread's hands included, plus the batches posted and not drained. Read it on
	 * the simulation thread; at the run's `RunEnded` it is the run's figure ([CommandStreamCapture] freezes it there).
	 * A cycle refused whole at translation is settled and never queued, so it is not counted. The figure is not part
	 * of the compared railway outcome.
	 */
	fun undrainedCycles(): Long = routingThread.undrainedCycles().toLong()

	/** Marks the run closed; its routing thread is not touched. */
	internal fun markClosed() {
		closed = true
	}

	/**
	 * Ends the run: marks it [closed], then stops its routing thread (a bounded wait, [RoutingThread.close]).
	 * Work posted before the close but not drained (low-level commands in [queue], refusals in [ledger]) is
	 * abandoned, never drained into a later run, and logged at WARN by the first close only (a run replaced by
	 * the next [RoutedPipeline.start] and then closed again by its own driver's bracket is counted once). It
	 * matters when the driver loop gives up before the simulation ends. A natural end or a Stop is unaffected:
	 * its last drain has taken everything the run could still act on; a batch routed after that drain is inert,
	 * and is only counted in the WARN.
	 */
	fun close() {
		markClosed()
		routingThread.close()
		if (!counted.compareAndSet(false, true)) return
		val commands = queue.approximateSize()
		val refusals = ledger.pendingRefusals()
		if (commands > 0 || refusals > 0) {
			runLogger.warn {
				"Routing run closed with $commands posted command(s) and $refusals refusal(s) not drained; " +
					"they are abandoned"
			}
		}
	}

	private companion object {
		private val runLogger = KotlinLogging.logger {}
	}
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
 * stamp log.
 *
 * What that guarantees: nothing of one run commits in, is reported in, or is stamped into the next. A run is
 * [RoutingRun.closed] on the simulation side when its simulation run ends ([endRun], wired by
 * [closeRunsAtRunEnd] to the context's `RunEnded`, which is delivered before `run()` returns and so before the
 * next run can start), and again, idempotently, when its driver loop ends or the next [start] replaces it. The
 * applier skips a closed run at the control step, so the control steps of a new run that come before its driver
 * thread has called [start] drain nothing at all, however late the earlier run's driver thread notices its end;
 * they never fall back to the run before. Closing at `RunEnded` is what makes this hold: the driver thread alone
 * can notice the end only after the next run has already begun.
 * What it does not guarantee: a cycle of the earlier run's driver that is still inside `plan()` when the new run
 * opens its hand-off can hand its batch into the new run (issue #1571, the driver run token). [current] is the
 * run in progress or the last one; before the first [start] it is the first run's, not started yet and drainable.
 *
 * Lifecycle: [start] before the dispatcher's first cycle and [close] after its last, once per run
 * ([withRoutingThread] brackets the driver loop with them).
 *
 * @param snapshotSource the latest published planning snapshot
 * @param routeTable the #1471 route table the translator reads, built at wiring before the routing thread starts
 *   (`buildRouteTable`, Issue #1588); only V2 commands read it. No default: the LLM arm and its replay pass the
 *   built table
 * @param handOff the high-level hand-off; in production the context's scoped one, which the actuator tools post to
 * @param hooks test seams of the routing thread
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutedPipeline(
	private val snapshotSource: PlanningSnapshotSource,
	private val routeTable: RouteTable,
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
	 * pipeline; every later run first replaces it with fresh state and closes the run before. The replacement is
	 * made under the lock (one writer of [current]); the wait for the old routing thread to stop is outside it.
	 * Close the returned run, not [current], when the run ends: a driver thread of an earlier run that ends late
	 * must not close the run that replaced it.
	 */
	fun start(): RoutingRun {
		var previous: RoutingRun? = null
		val run =
			synchronized(lock) {
				// A run closed at its RunEnded before its driver started it is replaced too: it is over.
				if (started || current.closed) {
					previous = current.also { it.markClosed() }
					current = newRun()
				}
				started = true
				current.also { it.routingThread.start() }
			}
		previous?.close()
		return run
	}

	/** Ends the current run ([RoutingRun.close]). */
	fun close() = current.close()

	/**
	 * Simulation side, at the end of a simulation run: marks the current run [RoutingRun.closed], so no later
	 * control step drains it. It does not wait: the run's routing thread is stopped by its driver's bracket
	 * ([withRoutingThread]) or by the next [start]. See [closeRunsAtRunEnd].
	 */
	fun endRun() = current.markClosed()
}

private val logger = KotlinLogging.logger {}

/**
 * Closes the routing run of this pipeline at the end of every simulation run of [env] ([RoutedPipeline.endRun] on
 * `RunEnded`).
 *
 * **Every host of a [RoutedPipeline] must call this, once, before the context's first run** (the context ignores
 * listeners registered later); the registration serves every later run of the context too. Today the hosts are
 * `ExampleRegistry.routedPipelineOf` (pinned per LLM example by `LlmExamplesLeaveActuatorCommandQueueTest`) and
 * `RoutedShuntingLoopRestartTest`. A host that skips it is not protected: the first control steps of a second run
 * on the same context could drain the first run's leftovers while its driver thread had not yet noticed the end.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
fun RoutedPipeline.closeRunsAtRunEnd(env: SimulationEnvironment) = env.onRunEnded { endRun() }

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
			run.close()
		}
	}
}
