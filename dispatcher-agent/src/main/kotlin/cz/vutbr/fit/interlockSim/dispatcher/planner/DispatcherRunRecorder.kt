/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejection
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejectionSink
import cz.vutbr.fit.interlockSim.dispatcher.PacingFigures

/**
 * Lifecycle recorder for a single dispatcher run.
 *
 * One [DispatcherRunRecorder] instance maps to exactly one [cz.vutbr.fit.interlockSim.context.DefaultSimulationContext]
 * lifetime — the Koin `scoped` binding ensures a fresh instance per context and makes `reset()`
 * unnecessary. The run conceptually starts at the first [onTick] call and ends at [finish].
 *
 * ## Thread safety
 *
 * - [onTick] is called on the dispatcher-agent-driver thread.
 * - [onActionOutcome] is called on the kDisco simulation thread.
 * - [snapshot] and [finish] may be called from any thread (e.g. the EDT or a sweep driver).
 *
 * All implementations must be thread-safe.
 *
 * ## Idempotency
 *
 * [finish] is idempotent: the first call freezes the terminal snapshot; later calls return the
 * already-frozen snapshot without side effects.  This makes double-calling from the GUI's
 * `STOPPED` handler and from a headless sweep driver harmless.
 *
 * @see DefaultDispatcherRunRecorder
 * @see RunSnapshotStore
 * @since Issue #845 (SP2c.22 — run identity and per-run JSON persistence)
 */
@JvmDefaultWithoutCompatibility // every caller is compiled with this build: no `DefaultImpls` bridges
interface DispatcherRunRecorder : OperatorRejectionSink {
	/**
	 * Opaque unique identifier for this run (UUID or timestamp-based string).
	 * Set at construction; never changes.
	 */
	val runId: String

	/**
	 * Records a completed planner tick.
	 *
	 * Called on the dispatcher-agent-driver thread after each tick completes.
	 * A tick still in flight at the moment [finish] is called is **not** counted — this
	 * is the documented in-flight caveat: the recorder reports state at the moment of the
	 * call, not a strict post-mortem of every tick ever started.
	 *
	 * @param record The completed tick's outcome record (from [PlannerTickListener]).
	 */
	fun onTick(record: TickRecord)

	/**
	 * Records the outcome of one action through the full validate-and-apply pipeline.
	 *
	 * Called on the kDisco simulation thread by the applier, and on the dispatcher-agent driver thread
	 * for the dropped batch of a cycle that reported no tick outcome (Issue #1477) — the same contract
	 * as [ActionOutcomeSink]; implementations must be thread-safe.
	 *
	 * @param outcome Complete outcome record for one dispatching action.
	 */
	fun onActionOutcome(outcome: ActionOutcome)

	/**
	 * The minimal run JSON of this run when the engine-liveness trigger of the run watchdog ended it and the run
	 * did not return within the grace period (Issue #1485): [engineStalledSnapshot] with this run's identity.
	 * Called on the watchdog's thread, while the simulation thread still spins, so it reads only the run's
	 * identity; the recorder is not finished. `null` (the default) for a recorder that cannot name its run.
	 *
	 * @param simTime The simulated time at which simulated time stopped.
	 * @param railwayOutcome The partial railway figures of the latest metrics snapshot.
	 */
	fun engineStalledSnapshot(
		simTime: Double,
		railwayOutcome: RailwayOutcome
	): DispatcherRunSnapshot? = null

	/**
	 * Records what the railway achieved during this run.
	 *
	 * Unlike [onTick] and [onActionOutcome], this is **not** an accumulator: the recorder cannot
	 * observe the railway itself, so the caller reads the figures from the simulation context and
	 * hands them over whole. Each call replaces the previously recorded outcome.
	 *
	 * Call it before [finish]; a call afterwards cannot change the frozen snapshot, matching the
	 * behaviour of every other counter on this interface.
	 *
	 * Figures the caller could not obtain must be left `null` rather than passed as `0` — see
	 * [RailwayOutcome] for why absent and zero are different answers.
	 *
	 * @param outcome The railway figures, with `null` for anything not measured.
	 *
	 * @since Issue #834 (SP2c.11)
	 */
	fun recordRailwayOutcome(outcome: RailwayOutcome)

	/**
	 * Adds [counts] to the counters of the counted automatics without an action path (Issue #1476): each
	 * row's [DispatcherRunSnapshot.countedAutomatics] entry and its author's
	 * [DispatcherRunSnapshot.actionsByAuthor] entry. An accumulator, like [onActionOutcome]: the run-end
	 * path adds the expiry and sweeper acts once, and a producer of C13 or C14 adds one per act. A call
	 * after [finish] cannot change the frozen snapshot.
	 */
	fun onCountedAutomatics(counts: Map<CountedAutomatic, Long>)

	/**
	 * Records the run's [CommandSource] (Issue #1476), replacing the one derived from the arm and model:
	 * the scripted source of #1479 calls it. Call it before [finish].
	 */
	fun recordCommandSource(source: CommandSource)

	/**
	 * Counts one parent the operator rejected in its SEMI_AUTO row (Issue #1619): [DispatcherRunSnapshot.operatorRejected].
	 * Not a denial and not an action. Called on the simulation thread; a no-op by default.
	 *
	 * The other [OperatorRejectionSink] events count the taken SEMI_AUTO rows (Issue #1729, F6), with the sink's no-op
	 * defaults: [onOperatorRowTaken] is [DispatcherRunSnapshot.operatorApproved] or
	 * [DispatcherRunSnapshot.operatorExpired], [onOperatorRowStale] is [DispatcherRunSnapshot.operatorApprovedStale] or
	 * [DispatcherRunSnapshot.operatorExpiredStale]. A recorder without the fields keeps them `null`.
	 */
	override fun onOperatorRejected(rejection: OperatorRejection) {
		// No count by default: a recorder without the field keeps `operatorRejected` null.
	}

	/**
	 * Records the run's command stream (Issue #1482): [recording] of the routing thread's drained commands and the
	 * [undrainedCycles] the run ended with. The snapshot then carries it with its D − N and D − O distributions and
	 * cycle counters, which count the cycles with a decision refused at translation, [refusedAtTranslation], too
	 * (Issue #1572). Only the LLM arm's routed path calls it; call it before [finish]. The default records nothing.
	 */
	fun recordCommandStream(
		recording: CommandStreamRecording,
		undrainedCycles: Long,
		refusedAtTranslation: Set<Long> = emptySet()
	) {
		// No stream by default: a recorder without the field keeps every schema-22 key null.
	}

	/**
	 * Records the source of the run's pacing figures (Issue #1618): the LLM arm's R10 pacing controller. The snapshot
	 * reads [figures] each time it is built and carries `pacingRateDistribution` and `secondsAtMinimumSpeed`; without
	 * a call both stay `null`. Call it before [finish]. The default records nothing.
	 */
	fun recordPacing(figures: () -> PacingFigures) {
		// No pacing by default: a recorder without the field keeps both schema-49 keys null.
	}

	/**
	 * Returns an immutable snapshot of the current accumulated metrics.
	 *
	 * May be called at any time during the run; the returned snapshot is independent of
	 * subsequent updates.  After [finish] this always returns the terminal frozen snapshot.
	 */
	fun snapshot(): DispatcherRunSnapshot

	/**
	 * Freezes the run and returns the terminal [DispatcherRunSnapshot].
	 *
	 * Idempotent: the first call freezes the snapshot and sets [endCause]; subsequent calls
	 * return the already-frozen snapshot without any side effect.
	 *
	 * @param cause Why the run ended.
	 * @return The terminal frozen snapshot.
	 */
	fun finish(cause: RunEndCause): DispatcherRunSnapshot

	/**
	 * Logs a final structured summary of the run metrics at INFO level.
	 *
	 * Safe to call more than once (read-only, no counter mutations).
	 * Called by `Frame`'s `STOPPED` handler.
	 *
	 * @param wiredDispatcher `false` for a run without a dispatcher, whose line names the arm
	 *   [DispatcherArm.NO_DISPATCHER] as its run JSON does, not this recorder's default arm (Issue #1955)
	 */
	fun logFinalSummary(wiredDispatcher: Boolean = true)
}
