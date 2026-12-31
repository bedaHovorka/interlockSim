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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamFigures
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejection
import cz.vutbr.fit.interlockSim.dispatcher.PacingFigures
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Default production [DispatcherRunRecorder] implementation.
 *
 * ## Run boundary
 *
 * One instance == one [cz.vutbr.fit.interlockSim.context.DefaultSimulationContext] lifetime.
 * The Koin `scoped` binding in [cz.vutbr.fit.interlockSim.dispatcher.di.dispatcherAgentModule]
 * ensures a fresh instance per context, so no `reset()` method is needed.
 *
 * - **Start**: the first [onTick] call.
 * - **End**: [finish] — idempotent; subsequent calls return the frozen snapshot.
 *
 * ## In-flight tick caveat
 *
 * A tick still in flight at the moment [finish] is called is **not** counted. The recorder
 * reports state at the moment of the call, not a strict post-mortem of every tick ever started.
 * This is the documented in-flight caveat preserved from [MeasuringPlanAdapter.logFinalSummary].
 * The same covers the denial figures: they are the frozen image of the one captured denial event
 * list (TSE 1553-I1) and may lag the recording side by the denials in flight — consistent with
 * this caveat, not an under-count bug.
 *
 * ## Thread safety
 *
 * [onTick] is called on the dispatcher-agent-driver thread; [onActionOutcome] on the kDisco
 * simulation thread by the applier and on the driver thread for the dropped batch of a cycle that
 * reported no tick outcome (`AgentLoopDriver.failUnreportedCycle`, Issue #1477). All counters use [AtomicLong] or [ConcurrentHashMap] with pre-populated
 * [AtomicLong] values, and latency samples use a [java.util.concurrent.ConcurrentLinkedQueue].
 * [snapshot] and [finish] may be called from any thread. The skipped NEXT SECTION offer group is
 * the one counter set [snapshot] reads under a lock ([offerStateLock]): its sums, its measured
 * flag, its failure counter and its streaks move together, so a snapshot copies the whole group
 * atomically and cannot observe one member updated and the others lagging (PR #1408 review round).
 *
 * ## Latency percentiles (Issue #834, SP2c.11)
 *
 * [onTick] appends [TickRecord.latencyMs] (when non-`null`) to an unbounded sample queue;
 * [buildSnapshot] takes a point-in-time copy and derives [DispatcherRunSnapshot.latencyP50Ms],
 * [DispatcherRunSnapshot.latencyP95Ms] and [DispatcherRunSnapshot.latencyMaxMs] from it using
 * [nearestRankPercentile] (nearest-rank convention — see its KDoc). An empty sample set (no
 * ticks carried a latency, e.g. an all-rule-based run) yields `null` for all three fields — the
 * same "absent is not zero" convention [RailwayOutcome] uses: `null` means *not measured*,
 * never *measured as none*. A `0` would misread as "the model answered in 0 ms".
 *
 * ## Railway outcomes (Issue #834, SP2c.11)
 *
 * [recordRailwayOutcome] takes the run's [RailwayOutcome] whole from a caller that can see the
 * simulation context — the recorder itself observes only the dispatcher. Until it is called (and
 * for runs where nobody calls it at all), the snapshot reports [RailwayOutcome.UNMEASURED], whose
 * every figure is `null`. That is deliberate: `null` means *not measured* and `0` means *measured
 * as none*, and a sweep that cannot tell them apart cannot rank on either.
 *
 * ## Stale-origin refusals after a silent non-idle cycle (Issue #1365)
 *
 * [onTick] remembers the correlation tick index of every silent LLM cycle on a non-idle station
 * ([TickRecord.silentNonIdleCycleIndex]); [onActionOutcome] counts an
 * [ApplyFailureCode.ORIGIN_NOT_CONTIGUOUS] apply failure into
 * [DispatcherRunSnapshot.staleOriginRefusalsAfterSilentCycle] when its decision carries one of those
 * indices ([AuthoredAction.tickIndex]) — that is, when the refused decision was **posted by the
 * silent cycle itself**. Before Issue #1413 those were the rule-based fallback's decisions computed
 * on the kept cycle observation, so their refusals were the ones attributable to it; a refusal of a
 * later cycle's decision is not counted. No producer since Issue #1413 (the fallback is absent by
 * construction): a silent cycle posts nothing, so the counter is always 0 in an LLM run. The index
 * is reported inside `plan()`, before `AgentLoopDriver` posts the cycle's decisions, so the queue's
 * post/drain hand-off orders it before the outcome it attributes.
 *
 * ## Skipped NEXT SECTION offers (Issue #1302)
 *
 * [onTick] sums [TickRecord.nextSectionOffers] — before Issue #1413 present only on the LLM cycle
 * endings that skipped the rule-based fallback, since then on every LLM cycle ending whose message
 * was shown to the model — into [DispatcherRunSnapshot.skippedNextSectionOffers],
 * [DispatcherRunSnapshot.offeredNextSectionHops] and
 * [DispatcherRunSnapshot.skippedNextSectionOffersStandingAtSignal]. It also keeps one streak per
 * train: consecutive ticks whose count names the train in
 * [NextSectionOfferCount.skippedTrainIds]. Any other tick ends the train's streak — one that
 * counts offers without skipping it, and one without a count at all (the fallback ran that cycle,
 * so the train was not left behind by the acted-cycle guard). The longest streak, in cycles and
 * in simulation seconds (last minus first [TickRecord.simTime] of the streak), separates one train
 * skipped for many cycles at a STOP signal — the #895 stall shape F8 names — from many trains
 * skipped once each, which the totals cannot.
 *
 * Measured or not (PR #1408 review round): an LLM run is measured unless a count failed — a run
 * whose cycles all fell back skipped nothing and measures `0`, but a run whose count attempt
 * threw ([TickRecord.nextSectionOffersFailed]) publishes the whole five-figure group absent, and
 * later successful counts do not rehabilitate it because the rule is run-level
 * (`offerCountFailures == 0`). Only a rule-based run with no count reports `null`; `null` still
 * means *not measured*, never *measured as none*. The whole group — sums, measured flag, failure
 * counter and streaks — moves under one lock ([offerStateLock]), so snapshots and the frozen
 * [finish] copy it atomically: no observer ever sees offered hops without their skipped offers,
 * or the flag flipped while the sums lag.
 *
 * ## Cut generations (Issue #1342)
 *
 * [onTick] counts every tick whose [TickRecord.generationCut] is set into
 * [DispatcherRunSnapshot.generationCutCycles] — the cycles of the run whose reply a `num_predict`
 * cut hit, whatever their recorded outcome. The no-emission cut ending is already visible as
 * `timeoutNoOpByCause[THINKING_TRUNCATED]`; the counter is the run JSON's structured trace for the
 * mixed cycles the emission seal leaves behind: a command from an earlier complete reply classified
 * their tick (as for any partial emission), and the cut still shows here. A counter, not a verdict:
 * `0` means every run with the field wrote after the cut detection ran and saw none (the
 * rule-based arm makes no LLM calls at all); `null` means not measured — a run JSON written before
 * schema 16, or a synthetic `TIMEOUT_ABORT` / `CRASH` snapshot whose child JVM never reported it.
 *
 * @param runId Opaque unique identifier (typically a UUID or `yyyyMMdd-HHmmss-<short-uuid>`).
 * @param arm Which dispatcher implementation arm is active.
 * @param params Fixed run parameters captured at run start.
 * @param modelProfileProvider Supplies the LLM run's model profile read at run start (Issue #1342), copied into
 *   every snapshot as [DispatcherRunSnapshot.modelProfile]; returns `null` for a run with no LLM. Called
 *   each time a snapshot is built, not at construction (Issue #1531): the recorder is built while
 *   the read is still running, so the LLM example passes `ModelProfileHolder::awaitBlocking`, which waits for
 *   the run's one read (bounded) and then always returns the same record.
 *
 * @since Issue #845 (SP2c.22 — run identity and per-run JSON persistence)
 */
class DefaultDispatcherRunRecorder(
	override val runId: String,
	private val arm: DispatcherArm,
	private val params: RunParameters,
	private val circuitBreaker: LlmCircuitBreaker? = null,
	private val modelProfileProvider: () -> ModelProfileRecord? = { null }
) : DispatcherRunRecorder {
	companion object {
		private val logger = KotlinLogging.logger {}

		/**
		 * The `denialsByCodeAndDetail` / [DenialEvent.detail] reason of a geometric denial built without a
		 * [GeometricReason] (a hand-built port result; the kernel always classifies), Issue #1464. The key
		 * vocabulary is the `:core` writer's, so a run without a dispatcher agent writes the same keys.
		 */
		const val UNCLASSIFIED_DETAIL: String = RunRecordJsonWriter.UNCLASSIFIED_DETAIL

		private val GEOMETRIC_DETAIL_KEYS: List<String> = RunRecordJsonWriter.GEOMETRIC_DETAIL_KEYS

		/**
		 * Commit codes outside `commitRefusalsByCode` (#1463 Q6): a pacing outcome and every code of
		 * [NOT_A_REFUSED_COMMAND] (the release refusal). One definition in the `:core` writer, so the JVM and the
		 * native run JSON cannot drift.
		 */
		private val NOT_COMMIT_REFUSALS: Set<DenialCode> = RunRecordJsonWriter.NOT_COMMIT_REFUSALS

		/** At most this many trains of `blockedBy` go into a [DenialEvent] (#1463 Q6). */
		private const val MAX_EVENT_BLOCKERS: Int = 3

		private fun geometricKey(reason: String): String = RunRecordJsonWriter.geometricDetailKey(reason)

		/**
		 * The end causes the run watchdog produces (Issue #1485) and the dispatcher failure bound's (Issue #1585),
		 * which ends the run the same way; each one is the watchdog's one act.
		 */
		private val WATCHDOG_END_CAUSES =
			setOf(RunEndCause.ENGINE_STALLED, RunEndCause.DISPATCHER_IDLE, RunEndCause.DISPATCHER_FAILURE_BOUND)

		/** The arms whose cycles call an LLM, so their snapshot carries [DispatcherRunSnapshot.ollamaReplyStats]. */
		private val LLM_ARMS = setOf(DispatcherArm.LLM_TOOL_CALLING, DispatcherArm.LLM_CONSTRAINED_JSON)
	}

	// ── Tick counters ────────────────────────────────────────────────────────

	// totalTicks is deliberately NOT a separate counter: onTick updates totalTicks and the
	// per-bucket counter in two atomic steps, so buildSnapshot reading both could observe a
	// tick in flight and trip the DispatcherRunSnapshot.init invariant (sum == total). The
	// snapshot's total is derived from the outcome-bucket sum in buildSnapshot instead.

	private val ticksByOutcome: ConcurrentHashMap<String, AtomicLong> =
		concurrentEnumCounters(TickOutcome.entries) { it.name }

	private val timeoutNoOpByCause: ConcurrentHashMap<String, AtomicLong> =
		concurrentEnumCounters(TimeoutNoOpCause.entries) { it.name }

	// Issue #1342 (owner ruling of 2026-11-27): every cycle whose reply was cut, whatever the
	// outcome its emissions classified — the run JSON's structured trace of the mixed cycles, which
	// the THINKING_TRUNCATED cause of timeoutNoOpByCause does not reach (see generationCutCycles).
	private val generationCutCycles = AtomicLong(0L)

	// Issue #1714 (F2): the cycles that failed after a partial emission, by cause, and those of them whose outcome
	// counts as an LLM success (left out of the success count). onTick increments both after the outcome bucket, and
	// buildSnapshot reads them BEFORE it copies the buckets (the reverse order), so every tick a snapshot subtracts is
	// already in its bucket sum and the success count never goes negative (#1721 review).
	private val failedAfterEmissionByCause: ConcurrentHashMap<SilentCycleCause, AtomicLong> =
		concurrentEnumCounters(SilentCycleCause.FAILED_AFTER_EMISSION)
	private val failedAfterEmissionSuccessTicks = AtomicLong(0L)

	// Issue #1639: the most LLM renewals of one cycle, and the cycles whose cap refused a call while a renewal was
	// emitted; the two per-cycle figures the action cap is sized from at the acceptance test.
	private val maxRenewalsPerCycle = AtomicLong(0L)
	private val cappedCyclesWithRenewal = AtomicLong(0L)

	// Issue #1635: eval_count and the thinking/content lengths of every /api/chat reply, per run and per cause.
	private val replyStatsAccumulator = OllamaReplyStatsAccumulator()

	// Issue #1637: the cycles whose message cut a dynamic prompt part, per part.
	private val promptPartCutCounter = PromptPartCutCounter()

	// ── Latency tracking ─────────────────────────────────────────────────────

	// One entry per TickRecord.latencyMs that was non-null (Issue #834, SP2c.11). A tick with no
	// meaningful latency (e.g. a construction site that predates the field) contributes nothing,
	// so the sample set can legitimately stay smaller than totalTicks. ConcurrentLinkedQueue
	// supports the same concurrent-add-while-iterating pattern as the AtomicLong/ConcurrentHashMap
	// fields above: onTick appends from the driver coroutine while buildSnapshot (invoked from
	// snapshot()/finish(), callable from any thread) takes an immutable point-in-time copy via
	// toList() before computing percentiles.
	private val latencySamplesMs: ConcurrentLinkedQueue<Long> = ConcurrentLinkedQueue()

	// ── Action-outcome counters ──────────────────────────────────────────────

	private val emittedByActionType: ConcurrentHashMap<String, AtomicLong> = ConcurrentHashMap()

	// The single denial store (Issue #1464, TSE 1553-I1): one entry per refusal, in arrival order; every denial
	// figure is a count over ONE captured copy of this list, so the figure group cannot disagree. Sorted and
	// numbered (repeat) only at snapshot time (#1463 Q6, TSE 8). Commit refusals arrive on the simulation
	// thread in drain order (commitSeq); pre-check ones on the driver thread (preCheckIndex). Each counter has
	// one writer thread, so each stage's numbering is deterministic.
	private val recordedDenials: ConcurrentLinkedQueue<RecordedDenial> = ConcurrentLinkedQueue()

	private val commitSeq = AtomicLong(0L)

	private val preCheckIndex = AtomicLong(0L)

	/** One refusal as it arrived, before the snapshot sorts it. */
	private data class RecordedDenial(
		val outcome: ActionOutcome,
		val denial: Denial,
		val seq: Long?,
		val actionIndex: Long?
	)

	private val actionsByAuthor: ConcurrentHashMap<String, AtomicLong> =
		concurrentEnumCounters(ActionAuthor.entries) { it.name }

	private val unattributedApplies = AtomicLong(0L)

	// Issue #1619: the SEMI_AUTO rows the operator rejected (one per parent).
	private val operatorRejectedCount = AtomicLong(0L)

	override fun onOperatorRejected(rejection: OperatorRejection) {
		operatorRejectedCount.incrementAndGet()
	}

	// Issue #1729 (F6): the taken SEMI_AUTO rows and their stale refusals, by whether the operator approved the row.
	private val operatorApprovedCount = AtomicLong(0L)
	private val operatorExpiredCount = AtomicLong(0L)
	private val operatorApprovedStaleCount = AtomicLong(0L)
	private val operatorExpiredStaleCount = AtomicLong(0L)

	override fun onOperatorRowTaken(approved: Boolean) {
		(if (approved) operatorApprovedCount else operatorExpiredCount).incrementAndGet()
	}

	override fun onOperatorRowStale(approved: Boolean) {
		(if (approved) operatorApprovedStaleCount else operatorExpiredStaleCount).incrementAndGet()
	}

	// Issue #1476: the counted automatics without an action path, every row present.
	private val countedAutomatics: ConcurrentHashMap<String, AtomicLong> =
		concurrentEnumCounters(CountedAutomatic.entries) { it.name }

	// Issue #1476: null until recorded; the snapshot then derives the source from the arm and model.
	private val commandSource = AtomicReference<CommandSource?>(null)

	// Issue #1482: the routed path's command stream and the cycles it left undrained, recorded once at run end; Issue
	// #1572: with the cycles that had a decision refused at translation.
	private val recordedCommandStream = AtomicReference<RecordedStream?>(null)

	/** The pacing figures' source of the LLM arm (Issue #1618), or `null` for a run without pacing. */
	private val pacingFigures = AtomicReference<(() -> PacingFigures)?>(null)

	private data class RecordedStream(
		val recording: CommandStreamRecording,
		val undrainedCycles: Long,
		val refusedAtTranslation: Set<Long>
	)

	// Correlation tick indices of the silent non-idle cycles (Issue #1365): written on the driver
	// thread by onTick, read on the sim thread by onActionOutcome. One entry per such cycle.
	private val silentNonIdleCycleIndices: MutableSet<Long> = ConcurrentHashMap.newKeySet()

	private val staleOriginRefusalsAfterSilentCycle = AtomicLong(0L)

	// Issue #1302: sums of TickRecord.nextSectionOffers; nextSectionOffersMeasured tells a measured
	// zero from "no tick carried a count" (absent is not zero), and offerCountFailures counts the
	// count attempts that threw (TickRecord.nextSectionOffersFailed) — one failure makes the whole
	// offer group unmeasured (PR #1408 review round). The sums, the flag, the failure counter and
	// the streak state below share ONE lock, so buildSnapshot copies the whole group atomically and
	// can never observe a torn group (one sum updated, the others not).
	private val skippedNextSectionOffers = AtomicLong(0L)

	private val offeredNextSectionHops = AtomicLong(0L)

	private val skippedStandingAtSignal = AtomicLong(0L)

	private val offerCountFailures = AtomicLong(0L)

	@Volatile
	private var nextSectionOffersMeasured = false

	// onTick runs on the driver thread and buildSnapshot/snapshot/finish on any thread, so the whole
	// offer group above (and the per-train skip streaks of Issue #1302) is guarded by one lock —
	// the PR #1408 review round widened the former streak-only lock to the whole group.
	private val offerStateLock = Any()

	private val openStreaks = mutableMapOf<String, SkipStreak>()

	private var longestStreakCycles = 0L

	private var longestStreakSimSeconds = 0.0

	/** One train's run of consecutive skipped-offer ticks: how many, and the first and last sim time. */
	private data class SkipStreak(
		val cycles: Long,
		val firstSimTime: Double,
		val lastSimTime: Double
	)

	/** Point-in-time copy of the whole offer state group, taken under [offerStateLock]. */
	private data class OfferState(
		val measuredByCount: Boolean,
		val skippedSum: Long,
		val offeredSum: Long,
		val standingSum: Long,
		val countFailures: Long,
		val streakCycles: Long,
		val streakSimSeconds: Double
	)

	// ── Railway outcome (Issue #834, SP2c.11) ────────────────────────────────

	// Not an accumulator: the recorder has no view of the railway, so the figures arrive whole
	// from whoever holds the simulation context (DispatcherRunSummaries on the live path) and the
	// last writer wins. Starts at RailwayOutcome.UNMEASURED — all-null — so a run nobody measured
	// reports every figure as absent rather than as a zero that would read as a measurement.
	private val railwayOutcome = AtomicReference(RailwayOutcome.UNMEASURED)

	// ── Terminal state ───────────────────────────────────────────────────────

	/** Frozen terminal snapshot; null while the run is still in progress. */
	private val frozenSnapshot = AtomicReference<DispatcherRunSnapshot?>(null)

	// ── DispatcherRunRecorder implementation ─────────────────────────────────

	override fun onTick(record: TickRecord) {
		ticksByOutcome.getValue(record.outcome.name).incrementAndGet()
		record.timeoutNoOpCause?.let { cause -> timeoutNoOpByCause.getValue(cause.name).incrementAndGet() }
		if (record.generationCut) generationCutCycles.incrementAndGet()
		record.failedAfterEmissionCause?.let { cause ->
			failedAfterEmissionByCause.getValue(cause).incrementAndGet()
			if (record.successOutcomeFailedAfterEmission) failedAfterEmissionSuccessTicks.incrementAndGet()
		}
		maxRenewalsPerCycle.accumulateAndGet(record.llmRenewals.toLong(), ::maxOf)
		if (record.actionLimitRefused && record.llmRenewals > 0) cappedCyclesWithRenewal.incrementAndGet()
		replyStatsAccumulator.record(record.ollamaReplies, SilentCycleCause.of(record.outcome, record.timeoutNoOpCause))
		promptPartCutCounter.record(record.promptCuts)
		record.latencyMs?.let { latencySamplesMs.add(it) }
		record.silentNonIdleCycleIndex?.let { silentNonIdleCycleIndices.add(it) }
		updateOfferState(record)
	}

	/** Issue #1485: this run's identity, read from the watchdog's thread (immutable fields and an atomic). */
	override fun engineStalledSnapshot(
		simTime: Double,
		railwayOutcome: RailwayOutcome
	): DispatcherRunSnapshot =
		cz.vutbr.fit.interlockSim.dispatcher.planner.engineStalledSnapshot(
			runId,
			arm,
			params,
			simTime,
			railwayOutcome,
			commandSource.get() ?: CommandSource.forArm(arm, params.model)
		)

	/**
	 * Applies [record]'s whole NEXT SECTION offer state inside one [offerStateLock] critical
	 * section — the three sums and the measured flag (Issue #1302), the failure count of a count
	 * attempt that threw ([TickRecord.nextSectionOffersFailed], PR #1408 review round), and the
	 * per-train skip streaks — so a snapshot concurrent with this tick sees either the tick's
	 * whole effect on the group or none of it. See the class KDoc, Issue #1302.
	 */
	private fun updateOfferState(record: TickRecord) {
		synchronized(offerStateLock) {
			record.nextSectionOffers?.let { count ->
				skippedNextSectionOffers.addAndGet(count.skipped.toLong())
				offeredNextSectionHops.addAndGet(count.offered.toLong())
				skippedStandingAtSignal.addAndGet(count.skippedStandingAtSignal.toLong())
				nextSectionOffersMeasured = true
			}
			if (record.nextSectionOffersFailed) offerCountFailures.incrementAndGet()
			// Extends the streak of every train [record] names as skipped and ends every other open
			// streak — also on a tick with no count (the fallback ran). See the class KDoc, Issue
			// #1302.
			val skipped = record.nextSectionOffers?.skippedTrainIds ?: emptySet()
			openStreaks.keys.retainAll(skipped)
			for (trainId in skipped) {
				val previous = openStreaks[trainId]
				val streak =
					previous?.copy(cycles = previous.cycles + 1, lastSimTime = record.simTime)
						?: SkipStreak(cycles = 1L, firstSimTime = record.simTime, lastSimTime = record.simTime)
				openStreaks[trainId] = streak
				longestStreakCycles = maxOf(longestStreakCycles, streak.cycles)
				longestStreakSimSeconds = maxOf(longestStreakSimSeconds, streak.lastSimTime - streak.firstSimTime)
			}
		}
	}

	override fun onActionOutcome(outcome: ActionOutcome) {
		// Emitted count per action type (all phases)
		emittedByActionType
			.getOrPut(outcome.authored.decisionKind) { AtomicLong(0L) }
			.incrementAndGet()

		// Typed denial event (Issue #1464); every denial figure and the legacy views derive from the event
		// list in buildSnapshot.
		outcome.denial?.let { denial -> recordDenial(outcome, denial) }

		// Author counts. Issue #1477: an action with no known author (AuthoredAction.isUnattributed)
		// goes to the unattributed counter only, never under an author — LLM included.
		val author = outcome.authored.author
		// `|| author == null` adds no case (isUnattributed covers it); it only smart-casts author below.
		if (outcome.authored.isUnattributed || author == null) {
			unattributedApplies.incrementAndGet()
		} else {
			actionsByAuthor.getValue(author.name).incrementAndGet()
		}

		// Issue #1365: a non-contiguous-origin refusal of a decision the silent cycle posted
		if (outcome.applyFailure == ApplyFailureCode.ORIGIN_NOT_CONTIGUOUS &&
			outcome.authored.tickIndex in silentNonIdleCycleIndices
		) {
			staleOriginRefusalsAfterSilentCycle.incrementAndGet()
		}
	}

	private fun recordDenial(
		outcome: ActionOutcome,
		denial: Denial
	) {
		val commit = denial.stage == DenialStage.COMMIT
		recordedDenials.add(
			RecordedDenial(
				outcome = outcome,
				denial = denial,
				seq = if (commit) commitSeq.getAndIncrement() else null,
				actionIndex = if (commit) null else preCheckIndex.getAndIncrement()
			)
		)
	}

	private fun geometricDetail(denial: Denial.Geometric): String = denial.reason?.name ?: UNCLASSIFIED_DETAIL

	override fun recordRailwayOutcome(outcome: RailwayOutcome) {
		railwayOutcome.set(outcome)
	}

	override fun onCountedAutomatics(counts: Map<CountedAutomatic, Long>) {
		counts.forEach { (automatic, count) -> countedAutomatics.getValue(automatic.name).addAndGet(count) }
	}

	override fun recordCommandSource(source: CommandSource) {
		commandSource.set(source)
	}

	override fun recordCommandStream(
		recording: CommandStreamRecording,
		undrainedCycles: Long,
		refusedAtTranslation: Set<Long>
	) {
		recordedCommandStream.set(RecordedStream(recording, undrainedCycles, refusedAtTranslation))
	}

	override fun snapshot(): DispatcherRunSnapshot {
		// Return the frozen terminal snapshot when the run has ended.
		frozenSnapshot.get()?.let { return it }
		return buildSnapshot(endCause = null)
	}

	override fun finish(cause: RunEndCause): DispatcherRunSnapshot {
		// Idempotent: only the first call freezes; subsequent calls return the frozen snapshot.
		val existing = frozenSnapshot.get()
		if (existing != null) return existing

		val terminal = buildSnapshot(endCause = cause)
		// compareAndSet ensures only one winner; loser reads the winner's value.
		return if (frozenSnapshot.compareAndSet(null, terminal)) {
			terminal
		} else {
			frozenSnapshot.get()!!
		}
	}

	override fun logFinalSummary(wiredDispatcher: Boolean) {
		val snap = snapshot()
		val arm = if (wiredDispatcher) snap.arm else DispatcherArm.NO_DISPATCHER
		val railway = snap.railwayOutcome
		logger.info {
			"[DispatcherRunRecorder] final summary runId=${snap.runId} arm=${arm.name} " +
				"totalTicks=${snap.totalTicks} " +
				"llmSuccessRate=${formatRate(snap.llmSuccessRate)} " +
				"actionableTickRate=${formatRate(snap.actionableTickRate)} " +
				"noOpRate=${formatRate(snap.noOpRate)} " +
				"invalidOutputRate=${formatRate(snap.invalidOutputRate)} " +
				"c7Clean=${snap.c7Clean} " +
				"terminalFallbackEngaged=${snap.terminalFallbackEngaged} " +
				"endCause=${snap.endCause} " +
				// Issue #834 (SP2c.11): what the railway achieved, so a single run is readable
				// without opening the JSON. `n/a` marks a figure nobody measured — never 0.
				"journeysCompleted=${formatFigure(railway.journeysCompleted)} " +
				"trainsEntered=${formatFigure(railway.trainsEntered)} " +
				"trainsExited=${formatFigure(railway.trainsExited)} " +
				"maxConcurrentTrains=${formatFigure(railway.maxConcurrentTrains)} " +
				"blockTransitions=${formatFigure(railway.blockTransitions)} " +
				"conflicts=${formatFigure(railway.conflicts)} " +
				"failedReservations=${formatFigure(railway.failedReservations)} " +
				// Issue #1280: contentions still open at run end, apart from the mid-run `conflicts`.
				"unresolvedAtRunEnd=${formatFigure(railway.unresolvedAtRunEnd)} " +
				// Issue #1074: the breaker figures, so one run is readable without opening the
				// JSON — same reasoning as the railway figures above (#834).
				"circuitBreakerState=${snap.circuitBreakerState ?: "n/a"} " +
				"circuitBreakerTotalSkips=${formatFigure(snap.circuitBreakerTotalSkips)} " +
				"circuitBreakerOpenCount=${formatFigure(snap.circuitBreakerOpenCount)} " +
				// Issue #1302: offered NEXT SECTION hops the LLM left without an accepted request
				// on cycles that skipped the fallback; `n/a` when no such cycle was counted.
				"skippedNextSectionOffers=${formatFigure(snap.skippedNextSectionOffers)} " +
				"offeredNextSectionHops=${formatFigure(snap.offeredNextSectionHops)} " +
				"skippedNextSectionOffersStandingAtSignal=" +
				"${formatFigure(snap.skippedNextSectionOffersStandingAtSignal)} " +
				"longestSkippedOfferStreakCycles=${formatFigure(snap.longestSkippedOfferStreakCycles)} " +
				"longestSkippedOfferStreakSimSeconds=${formatFigure(snap.longestSkippedOfferStreakSimSeconds)}"
		}
		// Issue #834 review finding #6: llmSuccessRate above is reclassified in #834 (idle ticks
		// moved RULE_FALLBACK -> LLM_NO_OP, and REVISED's cap-full no_op turns former fallback ticks
		// into LLM successes) and is not comparable to a pre-#834 run's rate.
		logger.info {
			"[DispatcherRunRecorder] note: llmSuccessRate is reclassified in #834 and not comparable " +
				"to pre-#834 runs"
		}
		// Issue #988: silent ticks with every train moving and a path ahead are relabelled from
		// LLM_SILENT_NONACTIONABLE to LLM_SILENT_ALL_MOVING (an LLM success), which raises both
		// llmSuccessRate and actionableTickRate for the same railway behaviour.
		logger.info {
			"[DispatcherRunRecorder] note: llmSuccessRate and actionableTickRate rise from #988 on " +
				"(LLM_SILENT_ALL_MOVING) and are not comparable to pre-#988 runs"
		}
		// Issue #927: actionableTickRate is a defaulted, not a genuinely measured, figure for any
		// snapshot decoded from a pre-#927 (schema version < 6) file — those files predate
		// TickOutcome.LLM_SILENT_NONACTIONABLE entirely, so the recorder that produced them could
		// never separate a genuinely non-actionable silent tick from a real RULE_FALLBACK tick.
		// The defaulted value (equal to llmSuccessRate — see DispatcherRunSnapshot's KDoc) is the
		// correct value for that data, but it is not the same claim as a run measured under the
		// current taxonomy. This branch is unreachable on the live path (buildSnapshot always
		// stamps CURRENT_SCHEMA_VERSION), but guards any future caller that reuses this method
		// against a snapshot loaded from an older file.
		if (snap.schemaVersion < DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_ACTIONABLE_TICK_RATE) {
			logger.info {
				"[DispatcherRunRecorder] note: actionableTickRate is defaulted (schema version " +
					"${snap.schemaVersion} predates Issue #927) and is not a genuine measurement — it " +
					"equals llmSuccessRate because pre-#927 snapshots cannot distinguish " +
					"LLM_SILENT_NONACTIONABLE ticks from RULE_FALLBACK ticks"
			}
		}
	}

	// ── Internal helpers ──────────────────────────────────────────────────────

	/**
	 * The LLM successes of a snapshot: the [TickOutcome.countsAsLlmSuccess] buckets of [byOutcome] minus
	 * [failedAfterEmissionSuccess], the cycles that failed after a partial emission and keep their success outcome but
	 * are no success (Issue #1714; the same rule as [TickRecord.countsAsLlmSuccess]).
	 */
	private fun successCountOf(
		byOutcome: Map<String, Long>,
		failedAfterEmissionSuccess: Long
	): Long =
		byOutcome.entries
			.filter { (k, _) -> TickOutcome.valueOf(k).countsAsLlmSuccess }
			.sumOf { it.value } - failedAfterEmissionSuccess

	private fun buildSnapshot(endCause: RunEndCause?): DispatcherRunSnapshot {
		// Read before the bucket copy below; see the failedAfterEmissionByCause field comment for why the order matters.
		val failedAfterEmissionSuccess = failedAfterEmissionSuccessTicks.get()
		val failedAfterEmission = failedAfterEmissionByCause.mapValues { it.value.get() }
		val byOutcome: Map<String, Long> = ticksByOutcome.mapValues { it.value.get() }
		val byCause: Map<String, Long> = timeoutNoOpByCause.mapValues { it.value.get() }
		// Derive total from the outcome-bucket sum so the snapshot is self-consistent under
		// concurrent onTick calls: the per-bucket counters are updated atomically and only
		// ever grow, so their sum cannot be observed mid-update. A separate totalTicks
		// counter would be updated in a different atomic step and could race a tick in flight,
		// tripping the DispatcherRunSnapshot.init invariant (sum(byOutcome) == total). The
		// snapshot reports state at the call moment (in-flight tick caveat): a tick whose
		// bucket has not yet been incremented is not counted, which matches that caveat.
		val total = byOutcome.values.sum()

		val successCount = successCountOf(byOutcome, failedAfterEmissionSuccess)
		// Issue #927: the actionable-rate denominator excludes LLM_SILENT_NONACTIONABLE ticks (a
		// silent-but-correct tick that was never actionable in the first place). The numerator is
		// deliberately the same successCount as llmSuccessRate's — countsAsLlmSuccess is already
		// false for LLM_SILENT_NONACTIONABLE, so it contributes to neither.
		val actionableDenominator =
			byOutcome.entries
				.filter { (k, _) -> TickOutcome.valueOf(k).countsTowardActionableRate }
				.sumOf { it.value }
		val noOpCount = byOutcome[TickOutcome.LLM_NO_OP.name] ?: 0L
		val timeoutNoOpCount = byOutcome[TickOutcome.TIMEOUT_NOOP.name] ?: 0L
		val repairedCount = byOutcome[TickOutcome.LLM_REPAIRED.name] ?: 0L

		val llmSuccessRate = if (total > 0L) successCount.toDouble() / total.toDouble() else 0.0
		val actionableTickRate =
			if (actionableDenominator > 0L) successCount.toDouble() / actionableDenominator.toDouble() else 0.0
		val noOpRate = if (total > 0L) noOpCount.toDouble() / total.toDouble() else 0.0
		val invalidOutputRate = if (total > 0L) timeoutNoOpCount.toDouble() / total.toDouble() else 0.0
		val repairSuccessRate = if (total > 0L) repairedCount.toDouble() / total.toDouble() else 0.0

		// Point-in-time copy so the three percentile computations below all see the same sample
		// set even if onTick appends concurrently (see the latencySamplesMs KDoc).
		val latencySamples = latencySamplesMs.toList()
		val latencyP50 = nearestRankPercentile(latencySamples, 50.0)
		val latencyP95 = nearestRankPercentile(latencySamples, 95.0)
		val latencyMax = nearestRankPercentile(latencySamples, 100.0)

		// Issue #1485: the watchdog's act follows the winning end cause, so a losing finish call or a live
		// snapshot never shows it; the WATCHDOG author's one act sits under its row C14 and joins actionsByAuthor.
		val watchdogActs = if (endCause in WATCHDOG_END_CAUSES) 1L else 0L
		// Added to the row, not written over it: nothing in production feeds WATCHDOG_STOP through
		// onCountedAutomatics, but a caller that does keeps its count.
		val counted: Map<String, Long> =
			countedAutomatics.mapValues { it.value.get() }.toMutableMap().also {
				it.merge(CountedAutomatic.WATCHDOG_STOP.name, watchdogActs, Long::plus)
			}
		// Issue #1476: the counted automatics join their authors' action counts, so the clean-run rule
		// reads one map; c7Clean below reads only RULE_FALLBACK and SAFETY_NET, which no automatic feeds.
		val automaticsByAuthor: Map<String, Long> =
			CountedAutomatic.entries
				.groupBy { it.author.name }
				.mapValues { (_, rows) -> rows.sumOf { counted.getValue(it.name) } }
		val byAuthor: Map<String, Long> =
			actionsByAuthor.mapValues { (author, count) -> count.get() + (automaticsByAuthor[author] ?: 0L) }
		val c7Clean =
			(byAuthor[ActionAuthor.RULE_FALLBACK.name] ?: 0L) == 0L &&
				(byAuthor[ActionAuthor.SAFETY_NET.name] ?: 0L) == 0L

		// One atomic breaker reading (Issue #1074, PR #1097 review): three independent volatile
		// reads could persist `OPEN` with the pre-transition `openCount` if a `plan()` thread is
		// mid-`recordFailure` while this snapshot is built.
		val breaker = circuitBreaker?.metricsSnapshot()
		// One atomic offer-group reading (PR #1408 review round): the measured flag, the three
		// sums, the failure count and the streak maxima are copied in ONE [offerStateLock] critical
		// section — separate reads could persist a torn group (offered hops without their skipped
		// offers, or the measured flag flipped while the sums still lag) while an onTick is
		// mid-update. Same reasoning as the breaker reading above.
		val (measuredByCount, skippedSum, offeredSum, standingSum, countFailures, streakCycles, streakSimSeconds) =
			synchronized(offerStateLock) {
				OfferState(
					measuredByCount = nextSectionOffersMeasured,
					skippedSum = skippedNextSectionOffers.get(),
					offeredSum = offeredNextSectionHops.get(),
					standingSum = skippedStandingAtSignal.get(),
					countFailures = offerCountFailures.get(),
					streakCycles = longestStreakCycles,
					streakSimSeconds = longestStreakSimSeconds
				)
			}
		// Issue #1302: an LLM run is measured even when every cycle fell back (0/0); only a
		// rule-based run that never carried a count leaves the figures absent. One failed count
		// drops the WHOLE five-figure group (PR #1408 review round): a figure the recorder cannot
		// vouch for is not a measurement, and post-failure successes do not rehabilitate the run —
		// the rule is run-level (countFailures == 0), not per-cycle.
		val offersMeasured = (measuredByCount || arm != DispatcherArm.RULE_BASED) && countFailures == 0L

		return DispatcherRunSnapshot(
			runId = runId,
			arm = arm,
			params = params,
			totalTicks = total,
			ticksByOutcome = byOutcome,
			timeoutNoOpByCause = byCause,
			llmSuccessRate = llmSuccessRate,
			actionableTickRate = actionableTickRate,
			noOpRate = noOpRate,
			invalidOutputRate = invalidOutputRate,
			repairSuccessRate = repairSuccessRate,
			emittedByActionType = emittedByActionType.mapValues { it.value.get() },
			// Both legacy views are filled from the typed denial counts by withDenialFigures (Issue #1464).
			rejectionsByCode = emptyMap(),
			applyFailuresByCode = emptyMap(),
			validAt1 = 0.0, // forward-looking — oracle not wired in SP2c.22
			correctAt1 = null,
			oracleAgreementAt1 = null,
			latencyP50Ms = latencyP50,
			latencyP95Ms = latencyP95,
			latencyMaxMs = latencyMax,
			actionsByAuthor = byAuthor,
			unattributedApplies = unattributedApplies.get(),
			terminalFallbackEngaged = false, // wired in SP2c.22 follow-up
			terminalFallbackTickIndex = null,
			c7Clean = c7Clean,
			completedNaturally = endCause == RunEndCause.NATURAL_COMPLETION,
			endCause = endCause,
			railwayOutcome = railwayOutcome.get(),
			circuitBreakerState = breaker?.state,
			circuitBreakerTotalSkips = breaker?.totalSkips,
			circuitBreakerOpenCount = breaker?.openCount,
			staleOriginRefusalsAfterSilentCycle = staleOriginRefusalsAfterSilentCycle.get(),
			skippedNextSectionOffers = if (offersMeasured) skippedSum else null,
			offeredNextSectionHops = if (offersMeasured) offeredSum else null,
			skippedNextSectionOffersStandingAtSignal = if (offersMeasured) standingSum else null,
			longestSkippedOfferStreakCycles = if (offersMeasured) streakCycles else null,
			longestSkippedOfferStreakSimSeconds = if (offersMeasured) streakSimSeconds else null,
			modelProfile = modelProfileProvider(),
			generationCutCycles = generationCutCycles.get(),
			commandSource = commandSource.get() ?: CommandSource.forArm(arm, params.model),
			countedAutomatics = counted,
			silentCyclesByCause = SilentCycleCause.countsFrom(byOutcome, byCause),
			javaRuntimeVersion = currentJavaRuntimeVersion()
		).withDenialFigures()
			.withStreamAndArmFigures(failedAfterEmission)
	}

	/**
	 * [this] with the command stream and the figures of the LLM arm: tool surface, renewal cycles, reply stats and
	 * pacing (Issue #1618). [failedAfterEmission] is the one copy of the failed-after-emission counters both
	 * `cyclesTimedOut` and `cyclesFailedAfterEmissionByCause` read, so a mid-run snapshot cannot disagree between them.
	 */
	private fun DispatcherRunSnapshot.withStreamAndArmFigures(
		failedAfterEmission: Map<SilentCycleCause, Long>
	): DispatcherRunSnapshot =
		withCommandStream(failedAfterEmission.getValue(SilentCycleCause.TIMEOUT))
			.withToolSurface()
			.withRenewalCycles()
			.withFailedAfterEmission(failedAfterEmission)
			.withOllamaReplyStats()
			.withPacing()

	/**
	 * [this] with the Ollama reply stats and the prompt-part cuts: present for an LLM arm (a measured zero when no
	 * reply came, Issue #1635), absent for the others. The context shifts of Issue #1637 are counted against the
	 * `num_ctx` of the run's own model profile, [DispatcherRunSnapshot.modelProfile].
	 */
	private fun DispatcherRunSnapshot.withOllamaReplyStats(): DispatcherRunSnapshot {
		if (arm !in LLM_ARMS) return this
		return copy(
			ollamaReplyStats = replyStatsAccumulator.snapshot(modelProfile?.numCtx),
			promptPartCuts = promptPartCutCounter.snapshot()
		)
	}

	/**
	 * [this] with the cycles that failed after a partial emission, by cause (Issue #1714): present for an LLM arm
	 * (every key of [SilentCycleCause.FAILED_AFTER_EMISSION], a measured zero included), absent for the others.
	 */
	private fun DispatcherRunSnapshot.withFailedAfterEmission(
		failedAfterEmission: Map<SilentCycleCause, Long>
	): DispatcherRunSnapshot {
		if (arm !in LLM_ARMS) return this
		return copy(
			cyclesFailedAfterEmissionByCause =
				SilentCycleCause.FAILED_AFTER_EMISSION.associate { it.name to failedAfterEmission.getValue(it) }
		)
	}

	/**
	 * [this] with the two per-cycle renewal figures (Issue #1639): present for an LLM arm (a measured zero), absent
	 * (`null`) for the others.
	 */
	private fun DispatcherRunSnapshot.withRenewalCycles(): DispatcherRunSnapshot {
		if (arm !in LLM_ARMS) return this
		return copy(
			maxLlmRenewalsInOneCycle = maxRenewalsPerCycle.get(),
			actionLimitCyclesWithRenewal = cappedCyclesWithRenewal.get()
		)
	}

	/**
	 * [this] with the tool surface the LLM was given (Issue #1588), derived from the run's prompt variant (one
	 * source); unchanged (both keys `null`) for an arm with no LLM. A variant that names no [PromptVariant] records
	 * the default surface with a WARN; a blank or untracked variant ([RunParameters.DEFAULT_PROMPT_VARIANT]) records
	 * it silently.
	 */
	private fun DispatcherRunSnapshot.withToolSurface(): DispatcherRunSnapshot {
		if (arm !in LLM_ARMS) return this
		val variant = params.promptVariant
		val parsed = PromptVariant.parse(variant)
		if (parsed == null && variant.isNotBlank() && variant != RunParameters.DEFAULT_PROMPT_VARIANT) {
			logger.warn {
				"Run $runId: the prompt variant '$variant' names no PromptVariant; recording the default tool " +
					"surface ${ToolSurface.DEFAULT}"
			}
		}
		val surface = parsed?.toolSurface ?: ToolSurface.DEFAULT
		return copy(toolSurface = surface.name, toolNames = surface.toolNames)
	}

	/** [this] with the pacing figures of the LLM arm (Issue #1618); unchanged (both keys `null`) without pacing. */
	private fun DispatcherRunSnapshot.withPacing(): DispatcherRunSnapshot {
		val figures = pacingFigures.get()?.invoke() ?: return this
		return copy(
			pacingRateDistribution = figures.pacingRateDistribution,
			secondsAtMinimumSpeed = figures.secondsAtMinimumSpeed
		)
	}

	override fun recordPacing(figures: () -> PacingFigures) {
		pacingFigures.set(figures)
	}

	/**
	 * [this] with the recorded command stream (Issue #1482) and its figures: the D − N and D − O distributions and
	 * the cycle counters. Unchanged (every key `null`) for a run that recorded no stream. [timedOutAfterEmission] is
	 * the deadline misses after a partial emission (Issue #1714), added to `cyclesTimedOut`.
	 */
	private fun DispatcherRunSnapshot.withCommandStream(timedOutAfterEmission: Long): DispatcherRunSnapshot {
		val (recording, undrained, refusedAtTranslation) = recordedCommandStream.get() ?: return this
		val figures = CommandStreamFigures.of(recording.commands, refusedAtTranslation)
		return copy(
			drainLagDnDistribution = figures.drainLagDn.mapKeys { it.key.toString() },
			drainLagDoDistribution = figures.drainLagDo.mapKeys { it.key.toString() },
			cyclesPartial = figures.cyclesPartial,
			cyclesRefused = figures.cyclesRefused,
			cyclesStale = figures.cyclesStale,
			cyclesUndrained = undrained,
			// Issue #1714: every TIMEOUT-caused deadline miss, the ones after a partial emission included.
			cyclesTimedOut = timeoutNoOpByCause.getValue(TimeoutNoOpCause.DEADLINE_MISS.name) + timedOutAfterEmission,
			emergencyLatencyBreaches = figures.emergencyLatencyBreaches,
			commandStream = CommandStreamRecord.of(recording)
		)
	}

	/**
	 * [this] with the typed denial figures (Issue #1464, #1463 Q6) and the two legacy views derived from them, all
	 * counts over ONE captured copy of the denial event list (TSE 1553-I1): every figure is a count over that one
	 * captured instance, so the group is internally consistent by construction — `sum(denialsByCode) ==
	 * denials.size` and every cross-figure identity holds mid-run and at finish, with no timing dependence.
	 *
	 * `denialsByCode` counts [events] and keeps the full [DenialCode.entries] key set in its order — never a
	 * `groupBy` over the events, which would drop the zero codes and reorder; `denialsByClass` sums those by-code
	 * counts, not the events' own class field — same group, same key order as the `:core` writer's.
	 */
	private fun DispatcherRunSnapshot.withDenialFigures(): DispatcherRunSnapshot {
		val recorded = recordedDenials.toList()
		val events = denialEvents(recorded)
		val atTranslation = recorded.filter { it.outcome.refusedAt == RefusalPoint.TRANSLATION }
		val byCode: Map<DenialCode, Long> =
			DenialCode.entries.associate { code -> code to events.count { event -> event.code == code.name }.toLong() }
		return copy(
			rejectionsByCode = RejectionCode.entries.associate { it.name to byCode.getValue(it.denialCode) },
			applyFailuresByCode = ApplyFailureCode.entries.associate { it.name to byCode.getValue(it.denialCode) },
			denialsByCode = byCode.mapKeys { it.key.name },
			denialsByClass =
				DenialClass.entries.associate { cls ->
					cls.name to byCode.filterKeys { it.denialClass == cls }.values.sum()
				},
			denialsByCodeAndDetail =
				GEOMETRIC_DETAIL_KEYS.associateWith { key ->
					events
						.count { event -> event.detail != null && geometricKey(event.detail) == key }
						.toLong()
				},
			commitRefusalsByCode =
				byCode
					.filterKeys { it.stage == DenialStage.COMMIT && it !in NOT_COMMIT_REFUSALS }
					.mapKeys { it.key.name },
			staleRefusals = byCode.getValue(DenialCode.STALE_SNAPSHOT),
			staleRefusalsByAuthor =
				ActionAuthor.entries.associate { author ->
					val stale = DenialCode.STALE_SNAPSHOT.name
					author.name to events.count { it.code == stale && it.author == author.name }.toLong()
				},
			// Issue #1572: the refusals the translator decided at N, a subset view of denialsByCode.
			translationRefusalsByCode =
				DenialCode.entries.associate { code -> code.name to atTranslation.count { it.denial.code == code }.toLong() },
			translationRefusalsByAuthor =
				ActionAuthor.entries.associate { author ->
					author.name to atTranslation.count { it.outcome.authored.author == author }.toLong()
				},
			operatorRejected = operatorRejectedCount.get(),
			operatorApproved = operatorApprovedCount.get(),
			operatorExpired = operatorExpiredCount.get(),
			operatorApprovedStale = operatorApprovedStaleCount.get(),
			operatorExpiredStale = operatorExpiredStaleCount.get(),
			denials = events
		)
	}

	/**
	 * The `denials[]` events in the snapshot's sorted denial order (#1463 Q6, TSE 8): by tick, then the commit
	 * refusals by seq (drain order), then the pre-check ones by cycle and action index, with `repeat` counted
	 * over that order.
	 */
	private fun denialEvents(recorded: List<RecordedDenial>): List<DenialEvent> {
		val ordered =
			recorded.sortedWith(
				compareBy<RecordedDenial>(
					{ it.outcome.authored.tickIndex },
					{ if (it.seq != null) 0 else 1 },
					{ it.seq ?: it.actionIndex }
				)
			)
		val repeats = RepeatCounter()
		return ordered.map { recorded -> recorded.toEvent(repeats.next(recorded.outcome)) }
	}

	private fun RecordedDenial.toEvent(repeat: Int): DenialEvent {
		val subject = outcome.subject
		val tick = outcome.authored.tickIndex
		return DenialEvent(
			tick = tick,
			seq = seq,
			cycleId = actionIndex?.let { tick },
			actionIndex = actionIndex,
			author = outcome.authored.author?.name,
			trainId = subject?.trainId.orEmpty(),
			command = subject?.command.orEmpty(),
			from = subject?.from.orEmpty(),
			to = subject?.to.orEmpty(),
			code = denial.code.name,
			denialClass = denial.denialClass.name,
			stage = denial.stage.name,
			detail = (denial as? Denial.Geometric)?.let { geometricDetail(it) },
			conflictKind = denial.conflictAt?.kind?.name,
			conflictAt = denial.conflictAt?.name,
			blockedBy = denial.blockedBy.take(MAX_EVENT_BLOCKERS),
			n = denial.ticks()?.first,
			d = denial.ticks()?.second,
			repeat = repeat
		)
	}

	/** The planned and drain ticks of a denial that carries them. */
	private fun Denial.ticks(): Pair<Long, Long>? =
		when (this) {
			is Denial.Stale -> n to d
			is Denial.PreconditionChanged -> n to d
			else -> null
		}

	/**
	 * Renders one railway figure, printing `n/a` for a figure nobody measured.
	 *
	 * Deliberately not `?: 0`: a zero in this line would be read as "the railway moved nothing",
	 * which is a different claim from "nothing measured it". See [RailwayOutcome].
	 */
	private fun formatFigure(value: Long?): String = value?.toString() ?: "n/a"

	/**
	 * Renders one simulation-seconds figure, printing `n/a` for a figure nobody measured — the
	 * [Double] form of the [Long] overload above, so the offer-streak seconds figure renders its
	 * absence through the same shared mechanism as every other figure on this line.
	 *
	 * Deliberately not `?: 0`: a zero in this line would be read as "no train ever waited at an
	 * offered signal", which is a different claim from "nothing measured it". See [RailwayOutcome].
	 */
	private fun formatFigure(value: Double?): String = value?.toString() ?: "n/a"
}
