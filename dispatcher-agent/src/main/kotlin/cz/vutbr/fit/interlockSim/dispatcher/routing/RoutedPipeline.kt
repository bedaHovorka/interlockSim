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
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.SettledPictureGate
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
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
	private val handOff: RoutingHandOff,
	hooks: RoutingThreadHooks,
	onFailureBound: (Throwable) -> Unit = {},
	semiAutoRows: SemiAutoRowHolder? = null,
	modeState: DispatcherModeState? = null
) {
	/** The parents of the routed commands. */
	val ledger = RoutedCommandLedger()

	/** The low-level queue the routing thread posts to and the simulation thread drains. */
	val queue = LowLevelCommandQueue()

	/** The per-command stamps (seq, cycle id, O, N, D), in memory. */
	val stamps = CommandStampLog()

	/** The routing thread. */
	val routingThread =
		RoutingThread(
			handOff,
			snapshotSource,
			routeTable,
			queue,
			ledger,
			hooks,
			onFailureBound = onFailureBound,
			semiAutoRows = semiAutoRows,
			modeState = modeState
		)

	/**
	 * Which observation shows what the last cycle did (Issue #1833): the applier reports every drain of the run to it,
	 * and the driver of a V2 LLM arm asks it before a cycle starts.
	 */
	val settledPicture =
		SettledPictureGate(
			settledCycleId = { routingThread.settledCycleId },
			heldCycleIds = { semiAutoRows?.pendingCycleIds().orEmpty() },
			publishedTick = { snapshotSource.latest().tick }
		)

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
	 * posted, the batch in the routing thread's hands included, plus the cycles posted, or held as SEMI_AUTO rows
	 * (Issue #1619), and not drained. Read it on the simulation thread; at the run's `RunEnded` it is the run's figure
	 * ([CommandStreamCapture] freezes it there).
	 * A cycle refused whole at translation is settled and never queued, so it is not counted. The figure is not part
	 * of the compared railway outcome.
	 */
	fun undrainedCycles(): Long = routingThread.undrainedCycles().toLong()

	/** The next [CommandId] of the run, from its hand-off's counter ([RoutingHandOff.nextId]). */
	fun nextId(): CommandId = handOff.nextId()

	/**
	 * Marks the run closed and ends its hand-off's run (Issue #1585: a later post is refused, counted and logged);
	 * its routing thread is not touched.
	 */
	internal fun markClosed() {
		closed = true
		handOff.endRun()
	}

	/**
	 * Ends the run: marks it [closed], then stops its routing thread (a bounded wait, [RoutingThread.close]).
	 * Work posted before the close but not drained (low-level commands in [queue], refusals in [ledger]) is
	 * abandoned and logged at WARN by the first close only (a run closed at its `RunEnded`, by the runtime's stop
	 * and again by its own driver's bracket is counted once). It matters when the driver loop gives up before the
	 * simulation ends. A natural end or a Stop is unaffected:
	 * its last drain has taken everything the run could still act on; a batch routed after that drain is inert,
	 * and is only counted in the WARN.
	 */
	fun close() {
		markClosed()
		routingThread.close()
		if (!counted.compareAndSet(false, true)) return
		if (settledPicture.refusedObservations > 0 || settledPicture.forcedOpenings > 0) {
			runLogger.info {
				"Settled-observation gate: ${settledPicture.refusedObservations} observation(s) waited out, " +
					"${settledPicture.forcedOpenings} forced opening(s)"
			}
		}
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
 * The off-thread command path of the LLM arm (Issue #1481; command-model ADR part 1 §1-§2), one per context and one
 * run per context:
 *
 * dispatcher thread → [handOff] → routing thread ([routingThread], the translator) → [queue] → the drain on the
 * simulation thread (`DispatchDecisionApplier` with `routed` set), which stamps every command into [stamps].
 *
 * The control arms (rule-based, `*Sync`, `:fast-sim`, the CI twins) do not use it: they keep the inline
 * translator and today's timing.
 *
 * **One run** (Issue #1585 PR 2, closing #1571). One context runs once (owner ruling R43): a GUI Start after Stop
 * builds a fresh context, with a fresh pipeline, hand-off and applier. The run identity is therefore the context,
 * with no run token: the pipeline's one [RoutingRun] ([current]) is built with it, [start] runs once and a second
 * [start] throws, as a second start of the dispatcher runtime and a second `run()` of a kDisco `Simulation` do.
 * The four paths of #1571 are closed by that: a late batch of one run cannot reach another run's hand-off or
 * routing run, because none is shared; a routing run is never replaced, so the simulation thread cannot read a run
 * that a [start] is about to close; and a hand-off whose run ended refuses a post, counts it and logs it.
 *
 * The run is [RoutingRun.closed] on the simulation side when its simulation run ends ([endRun], wired by
 * [closeRunsAtRunEnd] to the context's `RunEnded`, delivered before `run()` returns), and again, idempotently,
 * when the context's dispatcher runtime stops and when its driver loop ends. The applier skips a closed run at the
 * control step. A run closed before its driver started it is not started: its routing thread never runs.
 *
 * Lifecycle: [start] before the dispatcher's first cycle and [close] after its last ([withRoutingThread] brackets
 * the driver loop with them).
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
	private val hooks: RoutingThreadHooks = RoutingThreadHooks.NONE,
	/** The context's SEMI_AUTO row holder (Issue #1619); `null` when the run has no operator mode. */
	val semiAutoRows: SemiAutoRowHolder? = null,
	private val modeState: DispatcherModeState? = null
) {
	private val lock = Any()
	private var started = false
	private var onFailureBoundInstalled = false

	/**
	 * Called once, on the routing thread, when the routing thread reaches the dispatcher failure bound (Issue
	 * #1585, closing #1574). The context's [DispatcherRuntime][cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime]
	 * installs its report here; nothing by default. Set once ([installOnFailureBound]), before the run starts.
	 */
	@Volatile
	var onFailureBound: (Throwable) -> Unit = {}
		private set

	/**
	 * Installs the failure-bound callback (Issue #1585), once, before the pipeline's routing thread starts (the
	 * wiring installs the runtime's report before the runtime starts). A second install throws.
	 *
	 * @throws IllegalStateException on a second installation.
	 */
	fun installOnFailureBound(callback: (Throwable) -> Unit) {
		synchronized(lock) {
			check(!onFailureBoundInstalled) { "The failure-bound callback of a routed pipeline is set once" }
			onFailureBoundInstalled = true
			onFailureBound = callback
		}
	}

	/** The routing state of the pipeline's one run (Issue #1585: one context runs once). */
	val current: RoutingRun =
		RoutingRun(
			snapshotSource,
			routeTable,
			handOff,
			hooks,
			{ failure -> onFailureBound(failure) },
			semiAutoRows,
			modeState
		)

	/** The parents of the current run's routed commands. */
	val ledger: RoutedCommandLedger get() = current.ledger

	/** The current run's low-level queue. */
	val queue: LowLevelCommandQueue get() = current.queue

	/** The current run's stamps. */
	val stamps: CommandStampLog get() = current.stamps

	/** The current run's routing thread. */
	val routingThread: RoutingThread get() = current.routingThread

	/**
	 * Starts the pipeline's run and returns it: its routing thread starts, unless the run was closed already (its
	 * simulation run ended before the driver got here).
	 *
	 * @throws IllegalStateException on a second start: one context runs once (Issue #1585, owner ruling R43).
	 */
	fun start(): RoutingRun =
		synchronized(lock) {
			check(!started) { "A routed pipeline runs once: one simulation context runs once (Issue #1585)" }
			started = true
			current.also { if (!it.closed) it.routingThread.start() }
		}

	/** Ends the current run ([RoutingRun.close]). */
	fun close() = current.close()

	/**
	 * At the end of the run (the simulation side's `RunEnded`, or the runtime's stop): marks the run
	 * [RoutingRun.closed], so no later control step drains it, and ends its hand-off's run. It does not wait: the
	 * run's routing thread is stopped by its driver's bracket ([withRoutingThread]). See [closeRunsAtRunEnd]. Every
	 * open SEMI_AUTO row is settled run ended ([SemiAutoRowHolder.endRun], Issue #1619).
	 */
	fun endRun() {
		current.markClosed()
		semiAutoRows?.endRun()
	}
}

private val logger = KotlinLogging.logger {}

/**
 * Closes the routing run of this pipeline at the end of the simulation run of [env] ([RoutedPipeline.endRun] on
 * `RunEnded`).
 *
 * **Every host of a [RoutedPipeline] must call this, once, before the context's run** (the context ignores
 * listeners registered later). Today the hosts are `ExampleRegistry.routedPipelineOf` (pinned per LLM example by
 * `LlmExamplesRouteThroughRoutingThreadTest`) and the hand-wired test harnesses. The run is closed on the simulation
 * side at once, so a control step after the run end drains nothing, however late the driver thread notices it.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
fun RoutedPipeline.closeRunsAtRunEnd(env: SimulationEnvironment) = env.onRunEnded { endRun() }

/**
 * [driverAction] bracketed by the run of the routing thread of [routed] (Issue #1481): [RoutedPipeline.start] before
 * the dispatcher's first cycle and the run's routing thread closed after its last, on the driver thread. The
 * pipeline runs once (Issue #1585). A failure to start is logged at ERROR and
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
