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
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.LatestObservationReader
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerTickListener
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.toActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.toDispatchObservation
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * Drives the dispatcher sense→decide→act loop from outside the kDisco kernel,
 * paced by [SimulationController.awaitIfPaused] / [SimulationController.throttle].
 *
 * Each call to [runCycle] executes one complete iteration:
 * 1. **SENSE**: reads one tick-stamped record from [dispatchLoopSensorPort] — the
 *    [SimulationSnapshot] together with the queue and block inputs of the same tick
 * 2. **DECIDE**: calls [DispatcherPlanner.plan] with a [DispatchObservation] built from
 *    that record
 * 3. **ACT**: posts the returned [cz.vutbr.fit.interlockSim.sim.DispatchDecision]s to
 *    [commandQueue] — a thread-safe handoff; the sim-thread
 *    [DispatchDecisionApplier] drains and applies them on the kDisco thread
 * 4. **PACE**: calls [SimulationController.awaitIfPaused] to honour pause/step
 *    requests, then [SimulationController.throttle] with the simulation-time delta
 *    since the previous cycle, minus the wall-clock time already elapsed since the previous
 *    cycle sensed its snapshot (converted to sim-time units) — see [runCycle]'s KDoc and
 *    Issues #926 and #1340 for why that subtraction is necessary
 *
 * ## Threading
 *
 * The driver runs on its own thread or coroutine; the kDisco kernel never blocks
 * on it (A6-safe from the SP0.5 design spec). The driver thread reads
 * [dispatchLoopSensorPort] (read-only, safe for off-thread access) and posts to
 * [commandQueue] (thread-safe). It never touches live simulation state.
 *
 * With a [cycleHandOff] (the LLM arm since Issue #1481) ACT hands the whole cycle — the actuator-tool emissions
 * collected in the hand-off during `plan()` and the returned batch — to the routing thread as one batch observed
 * at the cycle's tick O, and nothing is posted to [commandQueue]. The routing thread translates it against the
 * latest published snapshot N and the simulation commits it at its first drain D after it arrives; neither
 * the simulation thread nor this thread waits for the other. The pacing of this thread (PACE below) is unchanged.
 *
 * ## SimulationController invariant
 *
 * [controller] is injected into the driver **only** — it is never passed to
 * [SimulationController][cz.vutbr.fit.interlockSim.context.SimulationEnvironment],
 * [DispatchObservation], or [DispatcherPlanner] implementations (locked invariant 3
 * from `docs/specs/2026-07-08-544-sp05-drive-loop-design.md`).
 *
 * ## DispatchObservation construction
 *
 * The observation combines the general-purpose [SimulationSnapshot] (signals, block
 * occupancy, train positions, timetables) with the ShuntingLoop-specific dispatch
 * inputs: the snapshot, the [DispatchObservation.unapprovedTrains] list and the block-input
 * lists all come from one atomic [DispatchLoopSensorPort.snapshot] read of the record the
 * simulation published for one tick (Issue #1354) — never a second read that could pair a
 * queue with another tick's snapshot. With the default sensor port (the perception port's
 * published snapshot and empty dispatch inputs), [cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher]
 * (via [cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter]) handles
 * this case gracefully (it returns [cz.vutbr.fit.interlockSim.sim.DispatchDecision.NoAction]).
 *
 * @param perceptionPort Read-only sense port for the railway network state; read only by the
 *   default [dispatchLoopSensorPort] (its published [NetworkPerceptionPort.snapshot], never a
 *   capture), so a driver wired with a real sensor port never touches it
 * @param planner        Pluggable planning function; must not retain the
 *   observation beyond the call or mutate simulation state. Readable so wiring tests can pin
 *   which planner a context was given (Issue #1303)
 * @param commandQueue   Thread-safe poster to which decisions are posted, drained and applied by the
 *   sim-thread applier: a rule-based arm's [DirectDecisionHandOff] (Issue #1483) or the [ActuatorCommandQueue]
 * @param controller     Pacing controller; injected into the driver **only** —
 *   never exposed to [cz.vutbr.fit.interlockSim.context.SimulationEnvironment] or
 *   policy implementations
 * @param snapshotSignal Optional sim-to-driver pacing signal. When non-null,
 *   [runCycle] blocks on [SnapshotSignal.await] (bounded — see its KDoc) at the top
 *   of each cycle instead of polling with [Thread.sleep], and — because a real
 *   signal already guarantees the resulting snapshot is fresh and has not been
 *   processed before — the `snapshot.simTime == prevSimTime` stale-tick guard is
 *   skipped too. The caller must arrange for [SnapshotSignal.signal] to be called on
 *   the sim thread from
 *   [cz.vutbr.fit.interlockSim.sim.ShuntingLoop.controlStepListener], AFTER
 *   `iteration()` publishes the per-tick `TickObservation` — NOT from
 *   [cz.vutbr.fit.interlockSim.sim.ShuntingLoop.snapshotCaptureHook], which
 *   `iteration()` calls BEFORE the publish and would wake the driver to read the
 *   previous tick's observation.
 *   `null` by default: preserves the original polling behaviour for callers that do
 *   not supply a signal (e.g. tests exercising [runCycle] directly against a mocked
 *   [perceptionPort] with no real sim thread to signal from). In polling mode (used only by
 *   tests; production wires a signal) the driver's idle time between ticks moves from
 *   [SimulationController.throttle] to the 1 ms stale-guard poll since Issue #1340.
 */
class AgentLoopDriver(
	perceptionPort: NetworkPerceptionPort,
	val planner: DispatcherPlanner,
	private val commandQueue: DecisionPoster,
	private val controller: SimulationController,
	/**
	 * Sensor port for the current per-tick dispatch-loop observation bundle
	 * (unapproved-train queue plus inner/outer block inputs) — the "sense" seam onto
	 * ShuntingLoop-specific inputs, together with the perception snapshot of the same tick.
	 * Its [DispatchLoopSensorPort.snapshot] is invoked ONCE per [runCycle] on the driver
	 * thread during SENSE; in production it reads the single
	 * [ShuntingLoop.getLatestObservation] @Volatile reference published atomically by the sim
	 * thread. Defaults to [DefaultDispatchLoopSensorPort.perceptionOnly]: an empty dispatch
	 * bundle paired with [perceptionPort]'s published snapshot, for wirings with no dispatch
	 * loop.
	 *
	 * [DispatchLoopSensorPort.snapshot] must be called at most once per cycle: it bundles the
	 * whole record — the three lists, the tick stamp and the perception snapshot — specifically
	 * so a reader never mixes fields from two different sim ticks. Reading the lists via the
	 * per-field accessors would defeat that guarantee.
	 */
	private val dispatchLoopSensorPort: DispatchLoopSensorPort =
		DefaultDispatchLoopSensorPort.perceptionOnly(perceptionPort),
	private val snapshotSignal: SnapshotSignal? = null,
	/**
	 * The [KoogAgentPlanAdapter] driving [planner], when [planner] is (possibly wrapped)
	 * LLM-backed — supplied explicitly by the wiring layer rather than detected via `is` on a
	 * `by`-delegated wrapper such as [MeasuringPlanAdapter].
	 *
	 * When non-null, this driver installs a [PlannerTickListener] on it and attributes each
	 * cycle's `commandQueue.postAll` call via [TickOutcome.toActionAuthor] on the tick
	 * outcome reported during this cycle's `plan()`. When `null` (the default — a pure deterministic
	 * planner such as [RuleBasedPlanAdapter]), every cycle is attributed
	 * [ActionAuthor.RULE_BASED] — safe because a synchronous rule-based planner has no
	 * internal LLM/fallback blend to distinguish.
	 *
	 * When non-null, this driver also installs a reader over its own [dispatchLoopSensorPort]
	 * as [KoogAgentPlanAdapter.latestObservationReader] (Issue #1343), so the adapter's
	 * fallback after a failed cycle decides on the latest record published through exactly
	 * the port [runCycle] senses from.
	 */
	private val plannerTickSource: KoogAgentPlanAdapter? = null,
	/**
	 * Optional observer receiving every [TickRecord] produced by [plannerTickSource].
	 *
	 * This class registers its own attribution listener on `plannerTickSource` via
	 * [KoogAgentPlanAdapter.addTickListener] in its `init` block, which fans out through a
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.CompositeTickListener] rather than claiming a
	 * single slot — a caller that registered a listener on `plannerTickSource` before constructing
	 * this driver keeps receiving ticks alongside this driver's own listener (Issue #713 Task 9).
	 * Before that fix, this class *overwrote* `plannerTickSource.tickListener` in its `init` block,
	 * so a caller that installed its own listener beforehand had it silently discarded — there was
	 * no seam at all onto which a run recorder could be wired, which is why
	 * `DispatcherRunRecorder.onTick` had no production caller and every per-run JSON reported
	 * `totalTicks = 0` (Issue #843).
	 *
	 * Invoked on the dispatcher-agent driver thread, synchronously inside `planner.plan()`.
	 * Implementations must be cheap and non-blocking; `DefaultDispatcherRunRecorder.onTick` is a
	 * counter increment.
	 *
	 * `null` for wirings with no recorder — the rule-based baseline included.
	 */
	private val onTickRecord: ((TickRecord) -> Unit)? = null,
	/**
	 * Receives every dispatching decision of a batch [runCycle] drops because the LLM-backed cycle
	 * reported no tick outcome (Issue #1477): each one as an [ActionOutcome] with a `null` author and
	 * [AuthoredAction.UNATTRIBUTED_TICK_INDEX], so the run recorder counts it in its unattributed-action
	 * counter (`unattributedApplies`) and the clean-run rule judges the run not clean. A
	 * [DispatchDecision.NoAction] is not an action and is not reported; an empty batch reports nothing.
	 *
	 * Invoked on the dispatcher-agent driver thread, like [onTickRecord]. In production it is the same
	 * [ActionOutcomeSink] the applier reports to (the aggregator and the run recorder, both thread-safe).
	 *
	 * The only production construction site (`ExampleRegistry`) always passes a non-null
	 * `CompositeActionOutcomeSink` (possibly with no delegates) on both arms; on the rule-based arm
	 * ([plannerTickSource] `null`) it is passed but can never be called. The parameter is nullable only
	 * so that test wirings without a recorder compile and behave as before.
	 */
	private val droppedActionSink: ActionOutcomeSink? = null,
	/**
	 * Minimum wall-clock spacing between the end of one cycle and the end of the next, in
	 * milliseconds. `0` (the default) imposes nothing and reproduces the original cadence.
	 *
	 * See [awaitMinimumCyclePeriod] for why this is a wall-clock floor rather than the
	 * simulated-time period #822 §5.5 describes.
	 */
	private val tickPeriodMs: Long = DispatcherRunConfig.DEFAULT_TICK_PERIOD_MS,
	/**
	 * Polled once, right after [DispatcherPlanner.plan] returns, to catch a cycle that was
	 * still in flight when the simulation stopped (Issue #1032). [AgentDriverLoop]'s own
	 * `isActive` check only runs *between* cycles, so a cycle whose `plan()` call is blocked
	 * for up to the LLM inference timeout can otherwise return long after the simulation has
	 * already finished and still unconditionally post a stale decision and pace against a
	 * controller/consumer that no longer belongs to a live run. Defaults to always-`true` so
	 * every caller that doesn't pass it (including every existing test) is unaffected.
	 *
	 * The predicate must flip to `false` on **every** run-end path, not only natural
	 * completion: in production it is wired to `ShuntingLoop::isSimActive`, whose flag the
	 * natural-end branch of `interLoopSleep` clears and whose
	 * [signalStopped][cz.vutbr.fit.interlockSim.sim.ShuntingLoop.signalStopped] clears on
	 * the GUI manual-stop path (the runner's interrupt never reaches the end-time branch).
	 * The resulting discard covers the cycle's returned batch and the PACE step; on the Koog
	 * tool-calling path, decisions the LLM emitted via actuator tools inside `plan()` are not
	 * retracted — see the guard comment in [runCycle] for why that is safe.
	 */
	private val isSimActive: () -> Boolean = { true },
	/**
	 * The high-level hand-off to the routing thread (Issue #1481), or `null` to post to [commandQueue] as before.
	 * The LLM arm passes the hand-off its actuator tools post to, so every decision of a cycle goes over together.
	 */
	private val cycleHandOff: RoutingHandOff? = null,
	/**
	 * The author of every decision of a planner without a [plannerTickSource] (Issue #1641): [ActionAuthor.RULE_BASED]
	 * by default, the rule-based arms. The scripted twin of the LLM arm passes [ActionAuthor.LLM]. A planner with a
	 * tick source takes its author from the cycle's tick outcome instead.
	 */
	private val plannerAuthor: ActionAuthor = ActionAuthor.RULE_BASED
) {
	companion object {
		private val logger = KotlinLogging.logger {}

		private const val NANOS_PER_MILLI: Long = 1_000_000L
	}

	/** Simulation time at the end of the most recently completed cycle; 0.0 before the first cycle. */
	private var prevSimTime: Double = 0.0
	private var hasProcessedSnapshot: Boolean = false

	/**
	 * Wall clock just before the most recently processed cycle read its snapshot (the record whose
	 * sim time is [prevSimTime]), or `null` before the first processed cycle. PACE measures the
	 * wall time elapsed since this mark (Issue #1340). Driver-thread-confined, like [prevSimTime].
	 */
	private var prevSenseMark: TimeSource.Monotonic.ValueTimeMark? = null

	/**
	 * The controller's speed multiplier as the most recently processed cycle's PACE step read it, or
	 * `null` before the first processed cycle. PACE prices the whole simDelta interval at the faster
	 * of this and the current multiplier (Issue #1340): a speed decrease the operator makes while a
	 * long inference blocks the driver must not price the interval at the new, slower rate — the sim
	 * matched that interval's sim time mostly at the pre-shift rate. Driver-thread-confined, like
	 * [prevSimTime].
	 */
	private var prevPaceSpeed: Double? = null

	/** A sensed record and the wall clock just before it was read. */
	private class SensedRecord(
		val record: DispatchLoopSnapshot,
		val sensedAt: TimeSource.Monotonic.ValueTimeMark
	)

	/**
	 * Wall clock at the end of the most recently completed cycle, or `null` before the first.
	 * Driver-thread-confined, like [prevSimTime].
	 */
	private var lastCycleEndNanos: Long? = null

	/**
	 * Most recent [TickOutcome] reported by [plannerTickSource]'s [PlannerTickListener], if any.
	 * `@Volatile` even though both writer (the listener callback) and reader (this class) run
	 * on the same driver thread/coroutine — matches this class's existing `@Volatile` usage
	 * for defensive safe publication.
	 */
	@Volatile
	private var lastTickOutcome: TickOutcome? = null

	init {
		// The listener fires synchronously inside plannerTickSource.plan()'s suspend body — every
		// call site (LLM actions, idle no-op, all-moving silent tick, both runFallback branches) runs
		// inline in KoogAgentPlanAdapter.plan, not in a spawned coroutine — so lastTickOutcome is always
		// fresh by the time plan() returns below in runCycle(). A throw from this listener (or
		// from any other) is caught by CompositeTickListener and cannot fail the cycle (Issue #999).
		plannerTickSource?.addTickListener(
			PlannerTickListener { record ->
				lastTickOutcome = record.outcome
				onTickRecord?.invoke(record)
			}
		)
		// Issue #1343: after a failed cycle (timeout, exception, agent-creation failure) the
		// adapter's rule-based fallback decides on the latest record published through this
		// driver's own sensor port, not on the cycle's stale observation. Reads only, never a
		// capture (constraint C3 of the F1 paused-clock ruling).
		plannerTickSource?.latestObservationReader = LatestObservationReader.fromPorts(dispatchLoopSensorPort)
	}

	private fun pauseUntilNextSnapshot() {
		try {
			Thread.sleep(1)
		} catch (_: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	/**
	 * Steps 0 (WAIT) and 1 (SENSE) of [runCycle], collapsed into one seam so the
	 * polling-vs-signal-based pacing branch lives in exactly one place instead of being
	 * re-decided at three separate points inside [runCycle] (the WAIT block, the
	 * [SimulationSnapshot.EMPTY] guard, and the stale-tick guard all used to test
	 * `snapshotSignal == null`/`!= null` independently).
	 *
	 * - Signal-based pacing ([snapshotSignal] non-null): blocks on [SnapshotSignal.await];
	 *   a `false` result (timeout) short-circuits with `null`. A `true` result already
	 *   guarantees the resulting snapshot is fresh and unprocessed, so neither the
	 *   [SimulationSnapshot.EMPTY] guard nor the stale-tick guard applies — see [runCycle]'s
	 *   KDoc for why re-deriving staleness here would be actively wrong.
	 * - Polling pacing ([snapshotSignal] `null`): no wait; the freshly read snapshot is
	 *   checked against [SimulationSnapshot.EMPTY] and against [prevSimTime] for staleness.
	 *
	 * In both modes, a short-circuit still calls [SimulationController.awaitIfPaused] so
	 * pause/step requests are honoured even on a no-op cycle.
	 *
	 * Both modes read [dispatchLoopSensorPort] exactly once; the guards test the record's
	 * [DispatchLoopSnapshot.snapshot] (Issue #1354).
	 *
	 * The wall clock is marked just before the read (Issue #1340: PACE measures from it). The mark is
	 * taken before the read; it may lag the publish by up to the driver's wake-up delay, which
	 * over-throttles the next cycle by at most that lag (under one control step) and never
	 * accumulates.
	 *
	 * @return the fresh tick-stamped record to process this cycle with its read mark, or `null`
	 *   if this call should short-circuit (see [runCycle]'s return-value contract).
	 */
	private suspend fun awaitFreshSnapshot(): SensedRecord? {
		if (snapshotSignal != null) {
			if (!snapshotSignal.await()) {
				controller.awaitIfPaused()
				return null
			}
			val sensedAt = TimeSource.Monotonic.markNow()
			val record = dispatchLoopSensorPort.snapshot()
			logger.debug { "AgentLoopDriver: sensed tick ${record.tick} at simTime=${record.snapshot.simTime}" }
			return SensedRecord(record, sensedAt)
		}

		val sensedAt = TimeSource.Monotonic.markNow()
		val record = dispatchLoopSensorPort.snapshot()
		val snapshot = record.snapshot
		logger.debug { "AgentLoopDriver: sensed tick ${record.tick} at simTime=${snapshot.simTime}" }
		if (snapshot === SimulationSnapshot.EMPTY) {
			controller.awaitIfPaused()
			pauseUntilNextSnapshot()
			return null
		}
		if (hasProcessedSnapshot && snapshot.simTime == prevSimTime) {
			// Polling-mode-only stale-tick guard. Not applicable in signal-based pacing:
			// SnapshotSignal.await already guarantees this snapshot was published for THIS
			// tick and has not been processed before, so re-deriving staleness from
			// simTime here would be redundant at best and actively wrong: it is exactly
			// this guard firing on a tick it should not have skipped that produced the
			// ~4% `trainsExited = 0` admission-stall residue that this parameter was
			// introduced to eliminate.
			controller.awaitIfPaused()
			pauseUntilNextSnapshot()
			return null
		}
		return SensedRecord(record, sensedAt)
	}

	/**
	 * Executes one complete sense→decide→act→pace cycle.
	 *
	 * This is a `suspend` function so that [SimulationController.awaitIfPaused] (which
	 * is itself `suspend`) can co-operatively yield the driver coroutine while the
	 * simulation is paused, without blocking the underlying OS thread.
	 *
	 * Cycle steps:
	 * 0. **WAIT** (signal-based pacing only, [snapshotSignal] non-null) — blocks on
	 *    [SnapshotSignal.await] until the sim thread has published a fresh snapshot for
	 *    this tick. Skipped entirely in polling mode ([snapshotSignal] `null`).
	 * 1. **SENSE** — one [DispatchLoopSensorPort.snapshot] read returns the tick-stamped
	 *    record: a consistent, frozen picture of the network state together with the queue
	 *    and block inputs of the same tick (SP4.1/SP4.2, Issue #1354).
	 * 2. **DECIDE** — the [planner] is called with an observation built from that one
	 *    record; nothing is read a second time. Immediately
	 *    after this suspending call returns, [isSimActive] is re-checked (Issue #1032): if the
	 *    simulation stopped while `plan()` was in flight, the decision is discarded and the
	 *    cycle short-circuits here, skipping ACT and PACE entirely — see [isSimActive]'s KDoc.
	 * 3. **ACT** — all returned decisions are posted to [commandQueue] in a single
	 *    atomic [ActuatorCommandQueue.postAll] call.  The sim-thread
	 *    [DispatchDecisionApplier] applies them; no simulation state is mutated on
	 *    the driver thread.
	 * 4. **PACE** — [SimulationController.awaitIfPaused] is called first (honours
	 *    pause/step requests), then [SimulationController.throttle] with the
	 *    simulation-time delta since the previous cycle, adjusted per #926 below
	 *    (wall-clock pacing).
	 *
	 * The simulation-time delta passed to [SimulationController.throttle] starts from the
	 * simulation time elapsed since the previous cycle. There is no previous
	 * cycle on the first call, so that delta is taken from the loop's start
	 * baseline — the same initial-delta convention used by the controlled event
	 * loop in [cz.vutbr.fit.interlockSim.context.DefaultSimulationContext].
	 *
	 * ## Throttle double-count fix (Issue #926)
	 *
	 * The wall-clock time actually spent inside [DispatcherPlanner.plan] during DECIDE — which
	 * can block for seconds on an async LLM call — is measured with a
	 * [kotlin.time.TimeSource.Monotonic] mark and subtracted from the simulation-time delta
	 * before it reaches [SimulationController.throttle]. Without this adjustment, `throttle()`
	 * would sleep for the *full* delta on top of the wall-clock time already elapsed inside
	 * `plan()`, double-counting that time and slowing every cycle far beyond the intended pace.
	 * The wall-clock measurement is converted into the same units as the simulation-time delta
	 * via [SimulationController.currentSpeedMultiplier] before subtraction, and the result is
	 * clamped at `0.0` (never negative) when `plan()` alone already consumed more wall-clock
	 * time than the tick's sim-time budget allows.
	 *
	 * ## No re-sleep of sim time already passed (Issue #1340)
	 *
	 * From the second processed cycle on, the subtracted wall time is everything since the previous
	 * cycle read its snapshot — its `plan()`, its own PACE sleep, any [tickPeriodMs] hold and this
	 * cycle's wait and `plan()` — not this cycle's `plan()` alone. The simulation-time delta spans
	 * exactly that interval (from the previous record's sim time to this one's), and the sim thread
	 * paces itself on the same controller, so that sim time has already been matched on the wall
	 * clock. Subtracting only `plan()` slept the previous cycle's sleep a second time: after one
	 * long cycle (a 30 s LLM timeout = about 60 sim s at speed 2) every later cycle saw the same
	 * gap and slept it again, so the cycle period ratcheted to the longest `plan()` for the rest
	 * of the run (Červený Újezd #1301 campaign run r02: dispatcher actions exactly 58 sim s apart
	 * after one timeout, then a 180 s stall). Now PACE sleeps only for sim time not yet matched on
	 * the wall clock: when the sim runs at the controller's speed that is at most the part of a
	 * control step not yet elapsed, and when the sim ran ahead of the wall clock (an unpaced sim
	 * thread) the driver still waits for the difference. A pause is honoured as before by
	 * [SimulationController.awaitIfPaused]; time spent paused only lowers the sleep, it never
	 * raises it. The first processed cycle has no previous read and keeps the #926 measure
	 * (`plan()` only) against the loop's start baseline.
	 *
	 * @return `true` if a full cycle actually ran (a decision batch — possibly empty —
	 *   was computed and posted, and [SimulationController.throttle] was called);
	 *   `false` if no decision batch was posted: either a no-op short-circuit before
	 *   DECIDE (an [SimulationSnapshot.EMPTY] / stale-tick / signal-timeout case —
	 *   nothing sensed, decided, posted, or throttled), or the Issue #1032 discard —
	 *   the cycle sensed and decided, but [isSimActive] reported the simulation
	 *   stopped while `plan()` was in flight, so the stale decision was dropped
	 *   before ACT/PACE. Callers that need to know whether a cycle's decisions were
	 *   actually posted before proceeding (e.g. a caller enforcing strict per-tick
	 *   ordering against the sim thread) must gate on this return value rather than
	 *   assume every call did real work — see
	 *   [cz.vutbr.fit.interlockSim.dispatcher.RuleBasedDispatcherDeterminismTest] for
	 *   why: releasing such a barrier unconditionally after a no-op call lets the sim
	 *   thread proceed before the corresponding decision is actually posted. A third
	 *   outcome returns neither value: an LLM-backed cycle with no tick outcome throws
	 *   [IllegalStateException] (see `@throws`).
	 * @throws IllegalStateException if an LLM-backed cycle (non-null [plannerTickSource]) returned
	 *   from `plan()` without reporting a tick outcome (Issue #1477). This cycle's RETURNED batch is
	 *   not posted; its dispatching decisions go to [droppedActionSink] as unattributed actions.
	 *   Actuator-tool emissions made inside `plan()` were already posted under [ActionAuthor.LLM] and
	 *   stay posted. A dropped release keeps a route locked (liveness, not safety). As on the
	 *   existing path where `plan()` itself throws, PACE is skipped for that cycle: no
	 *   [SimulationController.awaitIfPaused], no [SimulationController.throttle] and no
	 *   [tickPeriodMs] floor.
	 */
	suspend fun runCycle(): Boolean {
		// 0. WAIT + 1. SENSE — see awaitFreshSnapshot's KDoc for the polling-vs-signal-based
		// pacing contract (this is the single seam where that branch is decided).
		val sensed = awaitFreshSnapshot() ?: return false
		val record = sensed.record
		val snapshot = record.snapshot

		// 2. DECIDE — call the pure dispatcher with a read-only observation.
		// The observation is the projection of the one record sensed above — published as one
		// @Volatile reference by ShuntingLoop.iteration() on the sim thread, so every field is
		// from the same sim tick (Issue #1354).
		val observation = record.toDispatchObservation()
		val planStart = TimeSource.Monotonic.markNow()
		// Issue #1477: forget the previous cycle's outcome, so a cycle that reports none is never
		// credited to the author of the cycle before. The listener fires synchronously inside plan().
		lastTickOutcome = null
		val decisions = planHandingOverOnFailure(observation, record.tick)
		logger.debug { "AgentLoopDriver: decided ${decisions.size} decision(s)" }

		// #1032: plan() may have blocked (up to the LLM inference timeout) long enough for the
		// simulation to stop while this cycle was still in flight. Acting on a stale decision now —
		// posting it, or pacing PACE's awaitIfPaused/throttle against a controller no longer tied to
		// a live run — is the "timeout after deadlock" hang: discard it and stop here instead.
		// The discard covers this cycle's returned batch and the PACE step. On the Koog tool-calling
		// path, decisions the LLM emitted via actuator tools are posted inside plan() itself and are
		// NOT retracted here — that is deliberate: after the simulation stops, the command queue is
		// never drained again (its only drain site runs from the dead sim thread) and the queue is
		// scoped to the run's Koin context, so a stale emission is inert and cannot reach a later run.
		if (!isSimActive()) {
			cycleHandOff?.discardCycle()
			logger.info {
				"AgentLoopDriver: simulation already stopped while this cycle was in flight " +
					"(simTime=${snapshot.simTime}) — discarding ${decisions.size} decision(s), " +
					"skipping ACT and PACE"
			}
			return false
		}

		// Attribute this cycle's decisions to the planner that produced them. postAll has no default
		// author (Issue #1477), and an LLM-backed cycle always reports its tick outcome before plan()
		// returns (see the listener in init; lastTickOutcome is cleared before every plan()), so a
		// cycle that reported none is a wiring defect: fail loudly rather than credit an unknown actor
		// to ActionAuthor.LLM. failUnreportedCycle reports the dropped batch as unattributed and throws;
		// AgentDriverLoop logs the failure at ERROR and goes on. Only this cycle's RETURNED batch is
		// not posted: actuator-tool emissions made inside plan() were already posted under LLM and stay
		// posted. A dropped release keeps a route locked (liveness, not safety).
		val author =
			if (plannerTickSource == null) {
				plannerAuthor
			} else {
				lastTickOutcome?.toActionAuthor ?: failUnreportedCycle(decisions, record.tick)
			}
		val reason = lastTickOutcome?.name ?: ""

		// 3. ACT — post decisions to the thread-safe handoff queue.
		// The sim-thread DispatchDecisionApplier drains and applies them; this
		// call never mutates simulation state on the driver thread.
		// Issue #1481: on the LLM arm the cycle goes over to the routing thread as one batch, never to commandQueue.
		val posted =
			if (cycleHandOff != null) {
				cycleHandOff.handOverCycle(record.tick, decisions, author, reason)
				true
			} else {
				commandQueue.postAll(decisions, author, reason)
			}
		if (!posted) {
			logger.warn {
				"AgentLoopDriver: commandQueue rejected ${decisions.size} decision(s) " +
					"(backpressure limit reached); decisions discarded for this cycle"
			}
		}

		// 4. PACE — honour pause/step requests, then throttle wall-clock time.
		//
		// First processed cycle (#926): the raw simDelta must not be thrown at throttle()
		// unadjusted — planner.plan() above may have blocked on real (async LLM) inference for a while, and that wall-clock
		// time was already "spent" from the operator's point of view. Passing the full simDelta
		// to throttle() on top of that would double-count it, sleeping again for time that has
		// already elapsed. wallElapsedInSimUnits converts the wall time actually spent inside
		// plan() into the same sim-time units as simDelta (via the controller's active speed
		// multiplier — the same conversion throttle() itself applies internally, just inverted),
		// so it can be subtracted before throttling. Clamped at 0.0: if plan() alone took longer
		// than the sim-time budget for this tick, there is no throttling left to do — a negative
		// duration would be meaningless. The clamp applies to every cycle.
		//
		// Every later cycle (#1340): the wall time is measured from the previous cycle's snapshot
		// read, not from this plan() call — simDelta spans that whole interval, and the sim already
		// matched it on the wall clock; see runCycle's KDoc. The interval is priced at the faster of
		// its two endpoint speed multipliers — the previous PACE's, kept in prevPaceSpeed, and the
		// controller's current one — so a down-shift the operator makes while a long inference is
		// blocking the driver prices the interval at the rate it actually mostly ran at, not at the
		// new, slower one (2.0 → 0.1 after one 60 sim s cycle priced the whole pre-shift interval at
		// 0.1 and made throttle() sleep again: about 570 s of wall clock). Residual: a speed that
		// flips up and back down INSIDE one interval still under-subtracts — both endpoints are then
		// the slow rate while the sim partly matched the fast mid-rate, so that one cycle sleeps
		// again. Pricing the interval segment by segment needs speed-change events, which the
		// controller does not offer.
		controller.awaitIfPaused()
		val simDelta = snapshot.simTime - prevSimTime
		val wallElapsed = (prevSenseMark ?: planStart).elapsedNow()
		val paceSpeed = controller.currentSpeedMultiplier()
		val pricedSpeed = max(paceSpeed, prevPaceSpeed ?: paceSpeed)
		val wallElapsedInSimUnits = wallElapsed.toDouble(DurationUnit.SECONDS) * pricedSpeed
		controller.throttle(max(0.0, simDelta - wallElapsedInSimUnits))
		awaitMinimumCyclePeriod()
		prevSimTime = snapshot.simTime
		prevSenseMark = sensed.sensedAt
		prevPaceSpeed = paceSpeed
		hasProcessedSnapshot = true
		return true
	}

	/**
	 * [planner]`.plan(observation)`. On the LLM arm (a [cycleHandOff]) a `plan()` that throws after its actuator
	 * tools emitted hands those emissions over at the failing cycle's own observed tick [observedTick], so their
	 * O and cycle-id stamps stay truthful and the next cycle's batch carries only its own decisions (Issue #1481);
	 * the old queue applied such emissions too. A cancellation discards them instead: the run is stopping. The
	 * failure is rethrown either way, for [AgentDriverLoop] to log and count.
	 */
	private suspend fun planHandingOverOnFailure(
		observation: DispatchObservation,
		observedTick: Long
	): List<DispatchDecision> =
		try {
			planner.plan(observation)
		} catch (e: CancellationException) {
			cycleHandOff?.discardCycle()
			throw e
		} catch (e: Throwable) {
			cycleHandOff?.handOverCycle(observedTick, emptyList(), ActionAuthor.LLM, "")
			throw e
		}

	/**
	 * The loud failure of an LLM-backed cycle that reported no tick outcome (Issue #1477).
	 *
	 * Before throwing, every dispatching decision of the dropped [decisions] batch goes to
	 * [droppedActionSink] as an unattributed action — a `null` author and
	 * [AuthoredAction.UNATTRIBUTED_TICK_INDEX] — so the run record carries the unattributed-action
	 * count the clean-run rule reads instead of no trace at all. [DispatchDecision.NoAction] is not an
	 * action and is skipped; an empty batch reports nothing.
	 *
	 * @throws IllegalStateException always
	 */
	private fun failUnreportedCycle(
		decisions: List<DispatchDecision>,
		observedTick: Long
	): Nothing {
		// Issue #1481: the actuator-tool emissions of the cycle stay handed over, as they stayed posted before.
		cycleHandOff?.handOverCycle(observedTick, emptyList(), ActionAuthor.LLM, "")
		droppedActionSink?.let { sink ->
			for (decision in decisions) {
				if (decision is DispatchDecision.NoAction) continue
				sink.onActionOutcome(
					ActionOutcome(
						phase = ActionPhase.EMITTED,
						denial = null,
						authored =
							AuthoredAction(
								author = null,
								reason = "",
								decisionKind = decision::class.simpleName ?: "Unknown",
								tickIndex = AuthoredAction.UNATTRIBUTED_TICK_INDEX
							)
					)
				)
			}
		}
		error(
			"AgentLoopDriver: the LLM planner returned without reporting a tick outcome; " +
				"the decisions of this cycle have no known author"
		)
	}

	/**
	 * Holds the driver until at least [tickPeriodMs] of wall clock has passed since the previous
	 * cycle ended. No-op at the default `0`.
	 *
	 * ## Why wall clock and not simulated time
	 *
	 * #822 §5.5 specifies a tick period in *simulated* seconds, and on the synchronous
	 * [DispatchTickLoop] path that is what it means. This driver is the asynchronous path, and its
	 * cadence is not its own to choose: ticks arrive from [SnapshotSignal], which the sim thread
	 * fires once per `ShuntingLoop` control step. Reinterpreting the parameter as a simulated-time
	 * period here would mean changing that control step — which lives in `core/` and is off limits
	 * (C10). The only period this driver can actually impose is a wall-clock floor between cycles,
	 * so that is what it imposes, and the run JSON records it as such.
	 *
	 * ## What it can and cannot do
	 *
	 * It can only ever make the loop *slower*. At the 10–25 s inference latency measured on
	 * `qwen2.5:7b-instruct`, any value below p95 latency is inert — the cycle already took longer
	 * than the floor. It is honoured, recorded and sweepable; whether it is *useful* at a given
	 * model's latency is exactly the sort of thing the #847 grid exists to answer, and the answer
	 * for a 7B on this station is "not below ~25 s".
	 *
	 * [kotlinx.coroutines.delay] rather than `Thread.sleep`: the driver runs inside `runBlocking`
	 * on a daemon thread shared with nothing else, but suspending keeps this consistent with
	 * [SimulationController.awaitIfPaused] above and leaves the thread interruptible.
	 */
	private suspend fun awaitMinimumCyclePeriod() {
		if (tickPeriodMs <= 0L) return
		val now = System.nanoTime()
		val previous = lastCycleEndNanos
		lastCycleEndNanos = now
		if (previous == null) return
		val elapsedMs = (now - previous) / NANOS_PER_MILLI
		val remainingMs = tickPeriodMs - elapsedMs
		if (remainingMs > 0) {
			logger.debug { "AgentLoopDriver: holding ${remainingMs}ms to honour tickPeriodMs=$tickPeriodMs" }
			delay(remainingMs)
			lastCycleEndNanos = System.nanoTime()
		}
	}
}
