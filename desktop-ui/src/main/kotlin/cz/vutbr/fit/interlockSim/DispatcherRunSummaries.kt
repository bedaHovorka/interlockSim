/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.QueueDepthFigures
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.DecisionRateReport
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayProgress
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.countedAutomaticsFrom
import cz.vutbr.fit.interlockSim.dispatcher.planner.progress
import cz.vutbr.fit.interlockSim.dispatcher.planner.toRailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.toUnfinishedRunOutcome
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CapturedRun
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.dispatcher.withQueueDepths
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsCollectionService
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import io.github.oshai.kotlinlogging.KotlinLogging
import org.koin.core.scope.Scope
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * End-of-run dispatcher reporting for headless (`example` mode) runs.
 *
 * ## Why this exists (Issue #847 round 4)
 *
 * `MeasuringPlanAdapter.logFinalSummary()` had exactly one caller anywhere in the codebase: the GUI
 * `Frame`. A headless run therefore produced only the modulo-10 periodic summaries — with 20-29
 * cycles per run, two lines and no final one. Everything #847's unattended sweep wants to know about
 * a run was either GUI-only or not recorded at all.
 *
 * Every summary here is read from the context **scope**, so it must be called inside
 * `context.use { … }`: the scope is closed with the context and resolution afterwards yields
 * nothing.
 *
 * Each component is optional and reported independently. A dispatcher-free example (plain
 * `shuntingLoop`, `multiTrainLoop`) resolves none of them and prints nothing — deliberately, because
 * a row of zeroes would read as "the dispatcher did nothing" rather than "there was no dispatcher".
 *
 * @since Issue #847 round 4 (PR #891)
 */
object DispatcherRunSummaries {
	private val logger = KotlinLogging.logger {}

	/**
	 * Which summaries were actually emitted, for wiring regression tests.
	 *
	 * A test asserting only "no exception was thrown" would pass just as happily against a version
	 * that resolved nothing — which is the exact defect being fixed.
	 */
	data class Reported(
		val plannerSummary: Boolean,
		val sweeperSummary: Boolean,
		val decisionRateSummary: Boolean
	)

	/**
	 * What [finishAndPersist] did with one run.
	 *
	 * [endCause] is the cause actually recorded, which is **not** always the one the caller asked
	 * for: a [RunEndCause.NATURAL_COMPLETION] over a railway that achieved nothing is recorded as
	 * [RunEndCause.STARVED] (Issue #930). The GUI reads it back to show the verdict without
	 * reading the railway a second time.
	 *
	 * @property file The JSON written for this run, or `null` when nothing was written — no
	 *   dispatcher recorder, neither a dispatcher agent nor a sweep-configured store, no store, or
	 *   the run was already persisted — or when the write was handed off ([pending]).
	 * @property endCause The cause recorded on the snapshot.
	 * @property railwayOutcome What the railway achieved, as read at run end.
	 * @property pending The write handed off to a background (non-daemon) thread (Issue #1482, fix round 1): a
	 *   manual stop of an LLM run that reported STOPPED before its simulation thread delivered
	 *   `RunEnded` waits there for the run's command stream; it completes with the file written, or
	 *   `null`. `null` when the run was persisted in the call.
	 * @property snapshot The frozen snapshot of a run that wired a dispatcher, as written (Issue #1622): the GUI's
	 *   run-health lines and run notices read it. `null` for a run with no dispatcher or no recorder, and when the
	 *   run end was handed off ([pendingSnapshot]).
	 * @property pendingSnapshot With [pending]: completes with the snapshot the handed-off run end froze (`null` for a
	 *   run with no dispatcher) (Issue #1622).
	 */
	data class Persisted(
		val file: Path?,
		val endCause: RunEndCause,
		val railwayOutcome: RailwayOutcome,
		val pending: CompletableFuture<Path?>? = null,
		val snapshot: DispatcherRunSnapshot? = null,
		val pendingSnapshot: CompletableFuture<DispatcherRunSnapshot?>? = null
	)

	/**
	 * Logs every dispatcher summary available in [scope].
	 *
	 * @return which summaries were emitted.
	 */
	fun log(scope: Scope): Reported {
		val planner = scope.publishedOrNull<MeasuringPlanAdapter>()
		val sweeper = scope.publishedOrNull<OrphanReservationSweeper>()
		val driverLoop = scope.agentDriverLoopOrNull()
		val signal = scope.publishedOrNull<DefaultSnapshotSignal>()

		planner?.logFinalSummary()
		sweeper?.logSummary()
		DecisionRateReport.log(signal, driverLoop, planner)

		return Reported(
			plannerSummary = planner != null,
			sweeperSummary = sweeper != null,
			decisionRateSummary = DecisionRateReport.line(signal, driverLoop, planner) != null
		)
	}

	/**
	 * The name a run started from an XML file records as its `example` (Issue #1328): the file's
	 * base name **with** its extension, never a path.
	 *
	 * For a file with an extension (`vyhybna.xml`) the name can never equal a registered example
	 * name, because none contains a dot (pinned by `DispatcherRunPersistenceTest`), so such a file
	 * run is never pooled with an example in the sweep report. A file without an extension that is
	 * named like an example would pool with it. Two files with the same name in different
	 * directories also pool — the accepted cost of keeping machine-specific paths out of the run JSON.
	 */
	fun fileRunName(sourceFile: File): String = sourceFile.name

	/**
	 * Closes the run's recorder and persists its snapshot as one JSON under the arm directory.
	 *
	 * ## Why this is here (Issue #847 round 4, R4-5)
	 *
	 * SP2c.22 (#845) deferred the headless `finish()` to "the sweep driver" — but that driver is
	 * #847, the task blocked on this pipeline producing anything at all. So no headless run ever
	 * finished a recorder or wrote a snapshot, `build/reports/dispatcher-runs/` was never created,
	 * and SP2c.23's aggregator (#846) rendered an all-zero report over an empty directory.
	 *
	 * `DispatcherRunRecorder.finish` is idempotent, so calling this from both the GUI Stop handler
	 * and a sweep driver is harmless — but *writing* is not idempotent, and a duplicated run file
	 * would inflate the run count that #846's `runCount >= 10` gate gates on. The already-finished
	 * case therefore returns `null` without writing. The run-end accounting this method performs
	 * before `finish()` (the railway outcome and the counted automatics) is one-shot per recorder
	 * for the same reason — see the `runEndAccountings` gate in the method body (PR #1518 review):
	 * two racing callers must not both add the accumulator rows.
	 *
	 * Must be called inside `context.use { … }`: everything is read from the context scope, which
	 * closes with the context.
	 *
	 * Issue #834 (SP2c.11) also sources the run's [RailwayOutcome] here — see [railwayOutcomeFrom]
	 * — because this is the last point at which the scope still holds both the simulation context
	 * and its main process.
	 *
	 * Issue #930 also decides here whether the run is recorded as [RunEndCause.STARVED] — see
	 * [starvationAdjusted].
	 *
	 * Issue #1482 (fix round 1): the LLM arm's command stream is never read from the simulation's state
	 * here. The simulation thread freezes it at the run's `RunEnded` ([CommandStreamCapture]); this
	 * call only takes the frozen run. A [RunEndCause.MANUAL_STOP] that comes before the run end (before Issue #1586
	 * the GUI reported STOPPED first, #1326; now only a run whose `RunEnded` never came) hands the accounting, the
	 * finish and the write off to a background
	 * thread, which waits for the run end as the KPI dashboard does ([runEndWait], 10 × 100 ms) and
	 * writes the run without a stream if it does not come; the call returns at once with
	 * [Persisted.pending]. Every other cause has its run end delivered already.
	 *
	 * @param example The registered example the run ran, persisted as [DispatcherRunSnapshot.example]
	 *   so the report never pools wall time across networks (Issue #1306). A GUI run passes its
	 *   example name, or [fileRunName] of the XML file it ran (Issue #1328); `null` when the caller
	 *   does not know it.
	 * @param processFailure The process failure that ended the run (Issue #1112), persisted as
	 *   [DispatcherRunSnapshot.processFailure]; `null` when no process failed.
	 * @param dispatcherJoinTimeoutSeconds The join bound when the join of the dispatcher thread at the run's end
	 *   timed out (Issue #1586), persisted as [DispatcherRunSnapshot.dispatcherJoinTimeoutSeconds]; `null` when the
	 *   join completed or the run had no dispatcher thread.
	 * @param runEndWait How long a handed-off manual stop waits for the run end.
	 * @return what was recorded, including the file written (`null` if this context has no
	 *   dispatcher recorder or store, the run was already persisted, or the write was handed off).
	 */
	fun finishAndPersist(
		scope: Scope,
		cause: RunEndCause,
		example: String? = null,
		processFailure: ProcessFailure? = null,
		dispatcherJoinTimeoutSeconds: Double? = null,
		runEndWait: RunEndWait = RunEndWait.DEFAULT
	): Persisted {
		val outcome = railwayOutcomeFrom(scope)
		val effectiveCause = starvationAdjusted(cause, outcome)
		val recorder =
			scope.getOrNull<DispatcherRunRecorder>()
				?: return Persisted(null, effectiveCause, outcome)
		// Issue #1641: the traffic the run ran, published by the wiring (null for a run that published none).
		val traffic = scope.publishedOrNull<TrafficIdentity>()
		// Issue #1625: the run's FATAL capture, read when the snapshot is labelled -- right before the write.
		val fatalCapture = RunFatalCapture.of(scope)
		// Issue #1624: the run's queue gauge, read when the snapshot is labelled (after the simulation thread ended).
		val queueGauge = scope.dispatcherRuntimeOrNull()?.queueGauge
		// Everything the run end needs is read from the scope here: a handed-off write runs after the scope closed.
		val end =
			RunEnd(
				recorder = recorder,
				cause = effectiveCause,
				outcome = outcome,
				labelled = {
					it
						.copy(
							example = example,
							processFailure = processFailure,
							dispatcherJoinTimeoutSeconds = dispatcherJoinTimeoutSeconds
						).withTraffic(traffic)
						.withFatalCapture(fatalCapture)
						.withQueueDepths(queueGauge?.figures() ?: QueueDepthFigures.NOT_MEASURED)
				},
				metrics = scope.getOrNull<MetricsCollectionService>(),
				sweeper = scope.publishedOrNull<OrphanReservationSweeper>(),
				capture = scope.publishedOrNull<CommandStreamCapture>(),
				store = persistingStore(scope),
				wiresDispatcher = wiresDispatcher(scope)
			)
		val capture = end.capture
		if (capture == null || isAccounted(recorder)) return complete(end, stream = null)
		// Issue #1482 (fix round 1, Copilot thread Asm1y): the command stream is frozen on the simulation thread at
		// RunEnded; this thread only takes the frozen run. A manual stop without RunEnded yet (#1326; since #1586 only
		// a run whose RunEnded never came) has its write handed off to a background thread, never the EDT.
		val stream = capture.tryClaim()
		if (stream != null || cause != RunEndCause.MANUAL_STOP) return complete(end, stream)
		val pending = CompletableFuture<Path?>()
		val pendingSnapshot = CompletableFuture<DispatcherRunSnapshot?>()
		// Not a daemon (fix round 2, N1): an application closed right after the stop still writes the run JSON; the
		// thread ends by itself after the bounded wait and the write. A failure is logged, as nobody else reads it.
		Thread({ persistAfterRunEnd(end, capture, runEndWait, pending, pendingSnapshot) }, "run-end-persistence").start()
		return Persisted(null, effectiveCause, outcome, pending, pendingSnapshot = pendingSnapshot)
	}

	/**
	 * How long a manual stop's handed-off write waits for the simulation thread's `RunEnded` (Issue #1482, fix
	 * round 1): [attempts] re-reads [intervalMillis] apart, the KPI dashboard's one-shot re-read (10 × 100 ms).
	 */
	data class RunEndWait(
		val attempts: Int,
		val intervalMillis: Long
	) {
		companion object {
			/** The dashboard's 10 × 100 ms. */
			val DEFAULT: RunEndWait =
				RunEndWait(CommandStreamCapture.RUN_END_WAIT_ATTEMPTS, CommandStreamCapture.RUN_END_WAIT_INTERVAL_MILLIS)
		}
	}

	/** What the run end of [finishAndPersist] needs, read from the scope before a hand-off. */
	private class RunEnd(
		val recorder: DispatcherRunRecorder,
		val cause: RunEndCause,
		val outcome: RailwayOutcome,
		/** The snapshot with the run's example, process failure and join time-out. */
		val labelled: (DispatcherRunSnapshot) -> DispatcherRunSnapshot,
		val metrics: MetricsCollectionService?,
		val sweeper: OrphanReservationSweeper?,
		val capture: CommandStreamCapture?,
		val store: RunSnapshotStore?,
		val wiresDispatcher: Boolean
	)

	/**
	 * The handed-off write of a manual stop: waits for the run end, then [complete]s it and completes [pending] with
	 * the file and [pendingSnapshot] with the snapshot (Issue #1622). A failure is logged at ERROR with its cause
	 * before both complete with it.
	 */
	private fun persistAfterRunEnd(
		end: RunEnd,
		capture: CommandStreamCapture,
		runEndWait: RunEndWait,
		pending: CompletableFuture<Path?>,
		pendingSnapshot: CompletableFuture<DispatcherRunSnapshot?>
	) {
		try {
			val done = complete(end, capture.awaitClaim(runEndWait.attempts, runEndWait.intervalMillis))
			pendingSnapshot.complete(done.snapshot)
			pending.complete(done.file)
		} catch (e: Exception) {
			logger.error(e) { "Persisting run ${end.recorder.runId} after its manual stop failed; its run JSON is lost" }
			pendingSnapshot.completeExceptionally(e)
			pending.completeExceptionally(e)
		}
	}

	private fun isAccounted(recorder: DispatcherRunRecorder): Boolean {
		val runEnd = runEndAccountingFor(recorder)
		return synchronized(runEnd.lock) { runEnd.accounted }
	}

	/**
	 * The store a run of [scope] is written to, or `null` when it is not written.
	 *
	 * The recorder and store are bound `scoped` on DefaultSimulationContext, so EVERY context can resolve them —
	 * including ones that never wired a dispatcher at all (`shuntingLoopSync` uses wireSynchronousDispatcher;
	 * `multiTrainLoop` wires nothing). Resolving them is therefore not evidence that a dispatcher ran, and writing on
	 * that basis would drop zero-tick files into the sweep directory that are indistinguishable from a real run whose
	 * dispatcher did nothing — while counting towards #846's `runCount >= 10` gate.
	 *
	 * AgentDriverLoop is installed only by wireDispatcherAgent, into this context's own holder (Issue #1317), so its
	 * presence is the precise signal that this context ran a dispatcher. Issue #676: a run a sweep launched is
	 * written too, whatever its wiring — the sweep set DispatcherRunConfig.runsRoot for it and waits for its JSON;
	 * without one it records the run as CRASH (the #1276 cervenyUjezd control arm).
	 */
	private fun persistingStore(scope: Scope): RunSnapshotStore? =
		if (scope.agentDriverLoopOrNull() == null && !sweepConfiguredStore(scope)) {
			null
		} else {
			scope.getOrNull<RunSnapshotStore>()
		}

	/** The run-end accounting, the finish and the write of [finishAndPersist], with the run's [stream]. */
	private fun complete(
		end: RunEnd,
		stream: CapturedRun?
	): Persisted {
		val recorder = end.recorder
		// Issue #834 (SP2c.11): hand the recorder what the railway achieved BEFORE finishing it.
		// finish() freezes the snapshot, so an outcome recorded afterwards would be dropped.
		//
		// PR #1518 review (first finding): the run-end accounting below — the railway outcome and
		// the Issue #1476 counted automatics — must happen ONCE per recorder and MUST freeze with
		// it. finish() is idempotent "precisely so several callers may invoke it" (SP2c.22) — the
		// GUI's Stop handler and a sweep driver both may — but the two additions are accumulators,
		// not replaces, so two callers that both complete their accounting before either finish()
		// freezes the snapshot double the persisted `countedAutomatics` C1-C6 rows and, through
		// them, their `actionsByAuthor` entries. The runEndAccountings gate makes the accounting
		// and the freeze of each recorder one critical section: the first caller under the lock
		// adds the rows and freezes; any racing or later caller skips the additions and its
		// finish() just returns the frozen snapshot. finish() itself is deliberately NOT deduped —
		// an earlier version that skipped it on the second caller silently stopped the GUI
		// finishing its recorder at all, which FrameDispatcherMetricsLogTest caught. Only the
		// *write*, further down, is deduped separately, because writing twice would put the same
		// run in the sweep directory twice and inflate #846's `runCount >= 10` gate.
		val runEnd = runEndAccountingFor(recorder)
		val snapshot =
			synchronized(runEnd.lock) {
				if (!runEnd.accounted) {
					recorder.recordRailwayOutcome(end.outcome)
					val record = end.metrics?.runRecord()
					// Issue #1476: the counted automatics without an action path -- the kernel's expiry
					// acts from the run record, the sweeper's acts from the sweeper -- added once,
					// before finish() freezes them.
					recorder.onCountedAutomatics(countedAutomaticsFrom(record, end.sweeper))
					recordCommandStream(end, stream, record)
					runEnd.accounted = true
				}
				recorder.finish(end.cause)
			}
		recorder.logFinalSummary(end.wiresDispatcher)
		// Issue #1622: the snapshot the GUI shows -- as written, and only for a run that wired a dispatcher.
		val shown = if (end.wiresDispatcher) end.labelled(snapshot) else null
		val store = end.store ?: return Persisted(null, end.cause, end.outcome, snapshot = shown)
		if (!writtenRecorders.add(recorder)) {
			logger.debug { "Run ${recorder.runId} already written; not writing it a second time" }
			return Persisted(null, end.cause, end.outcome, snapshot = shown)
		}
		return try {
			val armed = if (end.wiresDispatcher) snapshot else withoutDispatcher(snapshot)
			Persisted(
				store.write(end.labelled(armed)),
				end.cause,
				end.outcome,
				snapshot = shown
			)
		} catch (e: IOException) {
			// A run whose measurement file cannot be written is a lost data point, not a failed
			// simulation: the run itself completed and its console summary is already logged. #847's
			// sweep detects the gap from the missing file rather than from a crashed process.
			logger.error(e) { "Failed to persist dispatcher run ${recorder.runId}" }
			Persisted(null, end.cause, end.outcome, snapshot = shown)
		}
	}

	/**
	 * Issue #1482: the LLM arm's command stream, its replay header and its railway outcome, recorded once with the
	 * rest of the run-end accounting, from the run frozen at its RunEnded ([stream]) and the immutable run [record].
	 */
	private fun recordCommandStream(
		end: RunEnd,
		stream: CapturedRun?,
		record: RunRecord?
	) {
		if (end.capture == null) return
		if (stream == null) {
			logger.warn {
				"Run ${end.recorder.runId} ended (${end.cause}) before its simulation thread delivered its run end; " +
					"its run JSON has no command stream"
			}
			return
		}
		end.recorder.recordCommandStream(stream.recording(record), stream.undrainedCycles, stream.refusedAtTranslation)
	}

	/**
	 * Writes the minimal run JSON of a run the run watchdog's engine-liveness trigger cancelled and that did not
	 * return within the grace period (Issue #1485, owner ruling): the guard calls it from its own thread, right
	 * before it ends the process, while the simulation thread still spins. So it reads only what is safe there: the
	 * recorder's run identity ([DispatcherRunRecorder.engineStalledSnapshot]) and the thread-safe
	 * [MetricsCollectionService.latestSnapshot]; the recorder is not finished and the run record does not exist.
	 *
	 * Written under the same rule as [finishAndPersist]: only for a run that wired a dispatcher agent or that a
	 * sweep pointed at its own runs root, and at most once per recorder.
	 *
	 * @param simTime The simulated time at which simulated time stopped.
	 * @param dispatcherJoinTimeoutSeconds The join bound when the join of the dispatcher thread timed out
	 *   (Issue #1586); `null` when it completed or was not done.
	 * @return The written file, or `null` when nothing was written.
	 */
	fun persistEngineStall(
		scope: Scope,
		simTime: Double,
		example: String? = null,
		dispatcherJoinTimeoutSeconds: Double? = null
	): Path? {
		val recorder = scope.getOrNull<DispatcherRunRecorder>() ?: return null
		if (scope.agentDriverLoopOrNull() == null && !sweepConfiguredStore(scope)) return null
		val store = scope.getOrNull<RunSnapshotStore>() ?: return null
		val outcome =
			scope.getOrNull<MetricsCollectionService>()?.latestSnapshot()?.toUnfinishedRunOutcome()
				?: RailwayOutcome.UNMEASURED
		val snapshot = recorder.engineStalledSnapshot(simTime, outcome) ?: return null
		if (!writtenRecorders.add(recorder)) return null
		return try {
			store.write(
				withDispatcherArm(scope, snapshot)
					.copy(
						example = example,
						dispatcherJoinTimeoutSeconds = dispatcherJoinTimeoutSeconds
					).withTraffic(scope.publishedOrNull<TrafficIdentity>())
					.withFatalCapture(RunFatalCapture.of(scope))
			)
		} catch (e: IOException) {
			logger.error(e) { "Failed to persist the stalled run ${recorder.runId}" }
			null
		}
	}

	/**
	 * Turns a [RunEndCause.NATURAL_COMPLETION] over a dead railway into [RunEndCause.STARVED].
	 *
	 * ## Why (Issue #930)
	 *
	 * `RunReportAggregator.runPassed` starts with `completedNaturally`, which
	 * `DefaultDispatcherRunRecorder` derives from the end cause. So a run recorded as
	 * [RunEndCause.NATURAL_COMPLETION] is a passing data point no matter what the railway did — and
	 * the GUI recorded *every* unattended run that way, because it had no liveness signal at all. A
	 * measured `tickPeriodMs=20000` run scored as a pass with journeys 0/7 and zero trains exited.
	 *
	 * The check lives on this shared path rather than in the GUI so both arms get it from one
	 * place: this is the only point on either the GUI Stop handler or the headless `Main.runExample`
	 * that already holds the railway figures. The headless arm keeps its own `RunCompletionCheck`
	 * time-shortfall test as well; the two are complementary, since a starved run reaches its
	 * horizon normally and a deadlocked one does not.
	 *
	 * ## Only NATURAL_COMPLETION is adjusted
	 *
	 * [RunEndCause.MANUAL_STOP], [RunEndCause.TERMINATED_EARLY], [RunEndCause.TIMEOUT_ABORT],
	 * [RunEndCause.CRASH], [RunEndCause.PROCESS_FAILED], [RunEndCause.ENGINE_RETRY_BOUND],
	 * [RunEndCause.ENGINE_STALLED] and [RunEndCause.DISPATCHER_IDLE] (Issue #1485) already say
	 * something more specific about why the run ended, and all of them already yield
	 * `completedNaturally = false`. Overwriting them would lose information and gain
	 * nothing.
	 *
	 * A short run that had no time to complete a journey is reported as starved, which is the
	 * literal truth about it: it achieved nothing. The sweep grid runs 333 s and 600 s horizons, so
	 * this is not a case the measurement pipeline hits.
	 *
	 * @return [cause] unchanged, or [RunEndCause.STARVED] when [cause] is a natural completion over
	 *   a railway measured to have achieved nothing.
	 */
	fun starvationAdjusted(
		cause: RunEndCause,
		outcome: RailwayOutcome
	): RunEndCause {
		if (cause != RunEndCause.NATURAL_COMPLETION) return cause
		if (outcome.progress() != RailwayProgress.STARVED) return cause
		logger.warn {
			"Run reached its end time but the railway achieved nothing: " +
				"journeysCompleted=${outcome.journeysCompleted}, trainsExited=${outcome.trainsExited}, " +
				"trainsEntered=${outcome.trainsEntered}, blockTransitions=${outcome.blockTransitions}. " +
				"Recording it as ${RunEndCause.STARVED} so it does not count as a passing run."
		}
		return RunEndCause.STARVED
	}

	/**
	 * Reads what the railway achieved during the run owned by [scope].
	 *
	 * ## From the run record (Issue #676, Goal 6 SP5)
	 *
	 * Every figure comes from the scoped [MetricsCollectionService], bound per simulation context
	 * in `CoreModule` for every context, through its run record contract
	 * ([MetricsCollectionService.runRecord]): no cast to the main process, so `MultiTrainLoop` and
	 * `ShuntingLoop` runs report the same figures. A run that has not ended yet — the GUI Stop
	 * handler can race the simulation thread — has no record; it gets the three figures of the
	 * thread-safe [MetricsCollectionService.latestSnapshot] and every other figure absent
	 * (`MetricsSnapshot.toUnfinishedRunOutcome`). The run-end accounting is not read: it belongs to the
	 * simulation thread and copies mutable maps, so reading it from the EDT could throw. For the same
	 * reason the leak gauge ([MetricsCollectionService.reportUnreleasedReservations]) runs only with a
	 * record; without one the snapshot's reservation counts are logged at INFO instead (Issue #1325).
	 *
	 * ## Absent, never zero
	 *
	 * A source that is not there yields `null`, not `0`. Substituting a zero would put a run that
	 * nothing measured into the sweep as a run in which no train moved — the misreading
	 * #847's sweep recorded under "Structurally empty columns". See
	 * [RailwayOutcome].
	 *
	 * ## Threading
	 *
	 * Called at run end, after the kDisco kernel has stopped, on the thread that ended the run
	 * (the `example` caller thread, or the EDT for the GUI). The record is an immutable value behind a
	 * volatile reference, so it needs no synchronisation; a manual stop that has not joined the
	 * simulation thread yet reads only [MetricsCollectionService.latestSnapshot].
	 *
	 * Must be called inside `context.use { … }`, like every other read in this object.
	 *
	 * @return the figures available for this run, with `null` for every one that is not.
	 */
	fun railwayOutcomeFrom(scope: Scope): RailwayOutcome {
		val metricsService = scope.getOrNull<MetricsCollectionService>() ?: return RailwayOutcome.UNMEASURED
		val record = metricsService.runRecord()
		if (record != null) {
			// Issue #936: the one run-end, quiesced read shared by the GUI and headless paths, so it is
			// where a leaked reservation can still be reported. Deliberately not folded into
			// RailwayOutcome. Safe here: the record is set only after the kernel stopped and the
			// run-end flush is done, so nothing writes the gauge's maps any more.
			metricsService.reportUnreleasedReservations()
			return record.toRailwayOutcome()
		}
		// Issue #1325: no record means a manual stop that the simulation thread may not have
		// finished yet; the gauge copies maps that thread still writes, so read only the snapshot.
		// A mid-run snapshot that still holds reservations is not a leak, hence INFO, not WARN.
		val snapshot = metricsService.latestSnapshot()
		logger.info {
			"Run ended without a run record; the leak gauge is skipped. Latest snapshot: " +
				"${snapshot.trainsHoldingReservations} trains holding reservations, " +
				"${snapshot.heldBlocks} held blocks"
		}
		return snapshot.toUnfinishedRunOutcome()
	}

	/**
	 * [snapshot] under [DispatcherArm.NO_DISPATCHER] when the run had no dispatcher at all (Issue #676
	 * fix round 1): no dispatcher agent and no capacity recorded, which every dispatcher wiring does
	 * (`recordCapacity` in `wireSynchronousDispatcher` and `wireDispatcherAgent`). The recorder's
	 * default arm is [DispatcherArm.RULE_BASED], which would count such a run, `multiTrainLoop` for
	 * one, towards the rule-based arm gate. A synchronous rule-based run keeps its arm.
	 */
	private fun withDispatcherArm(
		scope: Scope,
		snapshot: DispatcherRunSnapshot
	): DispatcherRunSnapshot = if (wiresDispatcher(scope)) snapshot else withoutDispatcher(snapshot)

	/**
	 * This snapshot with the in-run FATAL count of [capture] (Issue #1625), read now; unchanged (both fields `null`,
	 * not measured) without a capture.
	 */
	private fun DispatcherRunSnapshot.withFatalCapture(capture: RunFatalCapture?): DispatcherRunSnapshot =
		if (capture == null) {
			this
		} else {
			// One read: the count and its first message of one moment (Issue #1625 review).
			val fatal = capture.snapshot()
			copy(capturedFatalSimExceptionCount = fatal.count, capturedFatalSimExceptionFirstMessage = fatal.firstMessage)
		}

	/** [snapshot] under [DispatcherArm.NO_DISPATCHER] (see [withDispatcherArm]). */
	private fun withoutDispatcher(snapshot: DispatcherRunSnapshot): DispatcherRunSnapshot =
		snapshot.copy(
			arm = DispatcherArm.NO_DISPATCHER,
			commandSource = CommandSource.forArm(DispatcherArm.NO_DISPATCHER, snapshot.params.model)
		)

	/**
	 * Whether the run owned by [scope] wired a dispatcher: a dispatcher agent, or a capacity
	 * recorded, which every dispatcher wiring does (Issue #676). Readable before the run starts,
	 * so `SweepCellArmAgreementTest` holds `SweepCell.arm` to the same answer.
	 */
	internal fun wiresDispatcher(scope: Scope): Boolean =
		scope.agentDriverLoopOrNull() != null ||
			scope.getOrNull<MetricsCollectionService>()?.capacityShownToDispatcher() != null

	/** Whether a sweep pointed this run at its own output directory (`DispatcherRunConfig.runsRoot`). */
	private fun sweepConfiguredStore(scope: Scope): Boolean = scope.getOrNull<DispatcherRunConfig>()?.runsRoot != null

	/**
	 * Recorders whose snapshot has already been written, so a second [finishAndPersist] for the
	 * same run does not write it twice.
	 *
	 * Keyed on the **recorder instance**, not on its `runId`. Two genuinely different runs sharing a
	 * run id is not merely theoretical: it is what a test double does by default, and keying on the
	 * id would let two consecutive runs collide. The instance is the run's real identity (one
	 * recorder per `DefaultSimulationContext` lifetime, per SP2c.22); the id is only its label.
	 *
	 * Process-wide because the two callers — the GUI `Frame`'s Stop handler and the headless
	 * `Main.runExample` — share no object other than the scope that is about to close. Growth is
	 * bounded by the number of runs in one process.
	 */
	private val writtenRecorders = ConcurrentHashMap.newKeySet<DispatcherRunRecorder>()

	/**
	 * The run-end accounting of [finishAndPersist], once per [DispatcherRunRecorder] (PR #1518
	 * review, first finding). The railway outcome and the counted automatics the run-end path adds
	 * are accumulators — unlike the recorder's counters they have no one-shot semantics of their
	 * own — and several lifecycle paths may call [finishAndPersist] for the same recorder: the two
	 * racing callers would otherwise both add the C1-C6 rows before either `finish()` freezes the
	 * snapshot, doubling the persisted values.
	 *
	 * [lock] serialises the accounting and the `finish()` it freezes with, so the second caller
	 * never freezes a snapshot without the first caller's rows: it enters the critical section
	 * after the first one released it, sees [accounted], and only reads the frozen snapshot. The
	 * flag is read and written only under [lock].
	 *
	 * Keyed on the recorder instance, like [writtenRecorders], and for the same reasons: the
	 * instance is the run's real identity, the id is only its label. It is keyed by **identity** —
	 * an [IdentityHashMap] — and not a `ConcurrentHashMap`: a test-double recorder (a relaxed
	 * MockK in `FrameDispatcherMetricsLogTest`) records every intercepted call, so a lookup that
	 * called the key's `hashCode` would leave an unverified `hashCode` in that recording and fail
	 * its `confirmVerified`; identity hashing never reaches the key's own methods. The map is
	 * guarded by its own monitor, which is taken and released around the lookup only, never nested
	 * with [RunEndAccounting.lock]. Growth is bounded by the number of runs in one process.
	 */
	private class RunEndAccounting {
		val lock = Any()

		var accounted = false
	}

	private val runEndAccountings: MutableMap<DispatcherRunRecorder, RunEndAccounting> = IdentityHashMap()

	/** The run-end accounting holder of [recorder], created under the map's monitor on first use. */
	private fun runEndAccountingFor(recorder: DispatcherRunRecorder): RunEndAccounting =
		synchronized(runEndAccountings) {
			runEndAccountings.getOrPut(recorder) { RunEndAccounting() }
		}
}

/**
 * This snapshot with the four traffic keys of [traffic] (Issue #1641, schema 37): `trafficSeed`,
 * `timetableRevision`, `timetableLevel` and `disturbanceRange`, the level and the range by name. A `null` [traffic]
 * (a run whose wiring published none) leaves all four `null`, as `RunRecordJsonWriter` writes them.
 */
internal fun DispatcherRunSnapshot.withTraffic(traffic: TrafficIdentity?): DispatcherRunSnapshot =
	copy(
		trafficSeed = traffic?.trafficSeed,
		timetableRevision = traffic?.timetableRevision,
		timetableLevel = traffic?.timetableLevel?.name,
		disturbanceRange = traffic?.disturbanceRange?.name
	)
