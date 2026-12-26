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
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable

/**
 * Immutable point-in-time snapshot of a single dispatcher run's accumulated metrics.
 *
 * Produced by [DispatcherRunRecorder.snapshot] (live, in-progress) or
 * [DispatcherRunRecorder.finish] (terminal, frozen).
 *
 * ## Schema versioning
 *
 * [schemaVersion] is incremented whenever fields are added or removed, or when an enum
 * vocabulary used by a stored field changes, so that the SP2c.23 aggregator can detect and
 * handle old JSON files without crashing. Current version: **22** (version 2 added
 * [railwayOutcome], Issue #834/SP2c.11; version 3 added [loggedFatalSimExceptionCount] and
 * [loggedFatalSimExceptionFirstMessage] under the now-superseded names; version 5 renamed those
 * fields to their current names, Issue #913; version 6 added [actionableTickRate], Issue #927;
 * version 7 added [RunEndCause.STARVED], Issue #930; version 8 added circuit-breaker end
 * state, Issue #1074; version 9 added [TickOutcome.LLM_SILENT_ALL_MOVING] to the outcome
 * vocabulary, Issue #988; version 10 split [RailwayOutcome.unresolvedAtRunEnd] out of
 * [RailwayOutcome.conflicts], Issue #1280; version 11 added
 * [staleOriginRefusalsAfterSilentCycle], Issue #1365, persisted the run record figures in
 * [railwayOutcome], Issue #676; version 12 added the skipped NEXT SECTION offer figures
 * from [skippedNextSectionOffers] to [longestSkippedOfferStreakSimSeconds], Issue #1302; version 13
 * added the performance row and [example], Issue #1306; version 14 added
 * [RailwayOutcome.refusedEntriesAtRunEnd], Issue #1457; version 15 added [modelProfile] and the
 * [TimeoutNoOpCause.THINKING_TRUNCATED] cause key, Issue #1342; version 16 added
 * [generationCutCycles], the owner ruling of the #1342 review round; version 17 added [commandSource],
 * [countedAutomatics] and [silentCyclesByCause] and the four automatic authors, Issue #1476; version 18
 * added [processFailure] and the end causes [RunEndCause.PROCESS_FAILED] and [RunEndCause.ENGINE_RETRY_BOUND],
 * Issue #1112; version 19 added the typed denial keys from [denialsByCode] to [denials] and deleted
 * `CONDITION_FAILED`, Issue #1464; version 20 added the run watchdog's end causes [RunEndCause.ENGINE_STALLED]
 * and [RunEndCause.DISPATCHER_IDLE], Issue #1485 — see [SCHEMA_VERSION_INTRODUCING_WATCHDOG_END_CAUSES]; version 21
 * added [staleRefusalsByAuthor], Issue #1481; version 22 added the command stream [commandStream], its D−N and D−O
 * distributions and the cycle counters, Issue #1482).
 *
 * ### Compatibility with version 1 and 2 files — decided, not discovered
 *
 * **Older run JSONs stay readable.** [railwayOutcome], [loggedFatalSimExceptionCount] and
 * [loggedFatalSimExceptionFirstMessage] all carry defaults ([RailwayOutcome.UNMEASURED] and `null`
 * respectively), so kotlinx.serialization supplies them for any document that lacks the key, and
 * [RunSnapshotStore.readAll] only skips files whose version is *greater* than
 * [CURRENT_SCHEMA_VERSION]. A version 1 or 2 run therefore loads with every railway figure and
 * the fatal-exception figures **absent**, which is the literal truth about it: nothing measured
 * those figures when it ran. The alternative — decoding old runs with zeroed fields — would let a
 * pre-fix run be ranked alongside a genuinely clean one, which is the whole point of keeping
 * absent and zero apart. `DefaultRunSnapshotStoreTest` pins this against a literal version 1
 * document.
 *
 * The guarantee is specific to adding *defaulted* fields. A future field without a default would
 * make version 1 files fail to decode — `readAll` would then skip them with a WARN rather than
 * crash, but they would be silently lost from any aggregate. Give new fields defaults.
 *
 * Type-widening a field from `Long` to `Long?` (as #834 review finding #3 did to the three latency
 * fields) is backward-compatible without a version bump: a stored `0` decodes into `Long?(0)`, and
 * only *new* rule-based / pre-inference-failure runs write `null`. The "absent is not zero"
 * convention is then honest for the latency figures the way it already is for [railwayOutcome].
 *
 * This is not hypothetical for [RunParameters]: its own properties were entirely non-defaulted
 * until Issue #834 (SP2c.11) added [RunParameters.inferenceTimeoutSeconds] and
 * [RunParameters.promptVariant] in this same version-2 wave. Both were given defaults precisely
 * to avoid the hazard above — see [RunParameters]'s own "No defaults on the original six fields"
 * KDoc for the full reasoning and why [schemaVersion] did not need a further bump for them.
 *
 * ## Invariant
 *
 * `ticksByOutcome.values.sum() == totalTicks`
 *
 * ## Map key encoding
 *
 * Enum-keyed maps (e.g. [ticksByOutcome], [rejectionsByCode]) use `Map<String, Long>` with
 * the enum constant name as the key so that kotlinx.serialization can write/read them as plain
 * JSON objects regardless of whether the key enum is `@Serializable`. Helper extension
 * functions on [DispatcherRunSnapshot.Companion] (e.g. [ticksByOutcomeTyped]) restore the
 * typed views for callers that need them.
 *
 * @property schemaVersion Schema version — increment on any breaking field change.
 * @property runId Opaque unique identifier for the run (UUID or timestamp-based string).
 * @property arm Which dispatcher implementation was active.
 * @property params Fixed run parameters captured at run start.
 * @property totalTicks Total number of completed ticks recorded via [DispatcherRunRecorder.onTick].
 * @property ticksByOutcome Per-[TickOutcome] tick counts as string-keyed map; must sum to [totalTicks].
 * @property timeoutNoOpByCause Per-[TimeoutNoOpCause] counts for [TickOutcome.TIMEOUT_NOOP] ticks.
 * @property llmSuccessRate Fraction of ticks counted as LLM successes (0.0–1.0); `0.0` when [totalTicks] = 0.
 *   Denominator is [totalTicks] — every tick, including [TickOutcome.LLM_SILENT_NONACTIONABLE]
 *   ones (Issue #927 does not change this rate's own contract; it introduces
 *   [actionableTickRate] alongside it).
 * @property actionableTickRate Fraction of *actionable* ticks (denominator: ticks where
 *   [TickOutcome.countsTowardActionableRate] is `true`, i.e. [totalTicks] minus
 *   [TickOutcome.LLM_SILENT_NONACTIONABLE] ticks) that counted as an LLM success (numerator:
 *   same [TickOutcome.countsAsLlmSuccess] ticks as [llmSuccessRate]'s numerator). `0.0` when the
 *   actionable-rate denominator is `0`. Issue #927: unlike [llmSuccessRate], a silent-but-correct
 *   tick is excluded from both numerator and denominator here, so a run with many genuinely
 *   non-actionable ticks does not get penalized (or padded) by them. Defaults to [llmSuccessRate]
 *   for a decoded pre-#927 (schema version < 6) snapshot: those files predate
 *   [TickOutcome.LLM_SILENT_NONACTIONABLE] entirely, so their `ticksByOutcome` never contains it
 *   and the two rates are, in fact, identical for that data — see [DefaultDispatcherRunRecorder]'s
 *   `logFinalSummary` for the caveat this default carries forward.
 * @property noOpRate Fraction of ticks that were [TickOutcome.LLM_NO_OP] (0.0–1.0).
 * @property invalidOutputRate Fraction of ticks that were [TickOutcome.TIMEOUT_NOOP] (0.0–1.0).
 * @property repairSuccessRate Fraction of [TickOutcome.LLM_REPAIRED] ticks among all ticks (0.0–1.0).
 * @property emittedByActionType Count of emitted actions grouped by action kind string.
 * @property rejectionsByCode Pre-queue rejection counts per [RejectionCode] name: from schema 19 the view of
 *   [denialsByCode] filtered to the [RejectionCode] names (#1463 Q6). A file before schema 19 may hold a name that
 *   no longer exists; [rejectionsByCodeTyped] skips it.
 * @property applyFailuresByCode Apply-time failure counts per [ApplyFailureCode] name: from schema 19 the view of
 *   [denialsByCode] filtered to the [ApplyFailureCode] names, so a commit code new in #1464
 *   (`UNRESOLVED_TRAIN`, `ROUTE_SEARCH_INCONCLUSIVE`) is not in it. Every file before schema 19 holds
 *   `"CONDITION_FAILED": 0`; [applyFailuresByCodeTyped] skips that name.
 * @property validAt1 Fraction of single-action ticks where the action was valid (0.0–1.0).
 * @property correctAt1 Fraction of valid single-action ticks that were also correct (oracle match); `null` when no oracle.
 * @property oracleAgreementAt1 Fraction of ticks where the LLM's top action matched the oracle's; `null` when no oracle.
 * @property latencyP50Ms Median tick latency in milliseconds; `null` when no tick carried a
 *   meaningful latency (e.g. the rule-based arm, or an LLM run whose every cycle failed before
 *   inference started) — *not measured*, never *measured as none* (see
 *   [nearestRankPercentile]'s "absent is not zero" convention). A [RunEndCause.TIMEOUT_ABORT]
 *   or [RunEndCause.CRASH] snapshot carries `null` here: the killed child JVM recorded no
 *   tick latency, so `RunReportAggregator` skips the run instead of pooling a zero.
 * @property latencyP95Ms 95th-percentile tick latency in milliseconds; `null` when unmeasured —
 *   also `null` on [RunEndCause.TIMEOUT_ABORT] / [RunEndCause.CRASH] snapshots, like
 *   [latencyP50Ms].
 * @property latencyMaxMs Maximum tick latency in milliseconds; `null` when unmeasured — also
 *   `null` on [RunEndCause.TIMEOUT_ABORT] / [RunEndCause.CRASH] snapshots, like [latencyP50Ms].
 * @property actionsByAuthor Count of actions per [ActionAuthor] name. From schema 17 (Issue #1476) it also
 *   holds the counted automatics of [countedAutomatics], added under their authors, so the clean-run rule
 *   ([CleanRunRule]) reads one map.
 * @property unattributedApplies Count of applied decisions whose correlation entry was missing: the
 *   unattributed-action counter of the clean-run rule (Issue #1476), which #1477 fills for every action
 *   without an author. Kept under its existing key.
 * @property terminalFallbackEngaged Whether the terminal fallback guard engaged during this run.
 * @property terminalFallbackTickIndex Tick at which the terminal fallback first engaged; `null` when [terminalFallbackEngaged] is false.
 * @property c7Clean Whether no [ActionAuthor.RULE_FALLBACK] or [ActionAuthor.SAFETY_NET] actions were observed.
 *   Deprecated as a gate term (Issue #1619): it does not see an [ActionAuthor.OPERATOR] action, so the run gate
 *   judges an `LLM` or `SCRIPTED` run by [CleanRunRule]; it is still written for old readers and the report.
 * @property completedNaturally Whether the run ended with [RunEndCause.NATURAL_COMPLETION].
 * @property endCause The cause that ended the run; `null` for in-progress snapshots from [DispatcherRunRecorder.snapshot].
 * @property railwayOutcome What the railway achieved — journeys completed, trains admitted and
 *   exited, movement events, conflicts and refused reservations. Every field inside is nullable
 *   and `null` means *not measured*, never *measured as none*; see [RailwayOutcome]. Defaults to
 *   [RailwayOutcome.UNMEASURED], which is both the honest value for a run nobody measured and
 *   what keeps schema-version-1 files decodable (see "Schema versioning" above).
 * @property loggedFatalSimExceptionCount Number of `[FATAL]: … at time` occurrences — matching
 *   any `SimulationException` subclass, not only the base class — found in this run's log by
 *   [cz.vutbr.fit.interlockSim.dispatcher.sweep.FatalExceptionScanner]. The match covers both
 *   caught exceptions whose handler called `logger.warn(e)` (Logback appends the exception's
 *   `toString()` to the log line) and uncaught exceptions printed by the JVM's
 *   `Thread.uncaughtExceptionHandler`. The scanner cannot distinguish the two cases from the log
 *   text alone; a nonzero value warrants manual inspection of the log. `null` means the log scan
 *   itself could not run (log missing or unreadable) — *not measured*, never *measured as none*;
 *   `0` is the positive finding that the log was read in full and contained no FATAL marker.
 *   `null` for any run recorded before this field existed (including runs that stored
 *   `fatalExceptionCount` under the pre-rename field name). Issue #1625: Logback renders a logged throwable as
 *   `<class name>: <message>`, without the marker, so this scan can count fewer than the in-run
 *   [capturedFatalSimExceptionCount]; the sweep report lists the runs whose two counts differ.
 * @property loggedFatalSimExceptionFirstMessage The first matching log line (trimmed), verbatim;
 *   `null` whenever [loggedFatalSimExceptionCount] is `null` or `0`.
 * @property circuitBreakerState State of the LLM circuit breaker when the snapshot was captured;
 *   `null` when this run had no LLM circuit breaker or predates this measurement — *not measured*,
 *   never *measured as never opened*. In particular, a synthetic `TIMEOUT_ABORT` or `CRASH`
 *   snapshot (written by `AiSweepDriver` via `abortedSnapshot` when a run exceeds
 *   `perRunTimeoutSeconds`, or exits without writing a run JSON) always has this field `null`: the
 *   child JVM was killed or exited before it could reach `finishAndPersist`, so its breaker state
 *   is unknowable from outside, not evidence that the breaker stayed closed. `TIMEOUT_ABORT` is
 *   exactly the run class most likely to show an OPEN breaker (LLM stall → breaker opens → run
 *   starves → per-run timeout), so reading its absence as "clean" would misread the runs it most
 *   needs to flag.
 * @property circuitBreakerTotalSkips Total LLM cycles skipped by the circuit breaker; `null` when
 *   the breaker was not measured — see [circuitBreakerState]'s `TIMEOUT_ABORT` / `CRASH` caveat,
 *   which applies here identically (never read `null` as `0`).
 * @property circuitBreakerOpenCount Number of times the circuit breaker opened; `null` when the
 *   breaker was not measured — see [circuitBreakerState]'s `TIMEOUT_ABORT` / `CRASH` caveat, which
 *   applies here identically (never read `null` as `0`).
 * @property staleOriginRefusalsAfterSilentCycle Number of [ApplyFailureCode.ORIGIN_NOT_CONTIGUOUS]
 *   apply failures of decisions emitted by a silent LLM cycle on a non-idle station (Issue #1365,
 *   part 1 of #1355). Such a cycle emits the rule-based fallback's decisions, computed on the kept
 *   cycle observation, which can be up to one inference window old; this counts how often the
 *   interlocking then refused one as a non-contiguous origin. **"Follows" means the refused decision
 *   was posted by the silent cycle itself** (its correlation tick index is that cycle's), not by any
 *   later cycle: only those decisions were computed on the kept observation, so only their refusals
 *   are attributable to it. A refusal of a decision the next cycle emitted on a fresh observation
 *   says nothing about the kept one. See [DefaultDispatcherRunRecorder] for how the attribution is
 *   made. A count, not a verdict: a refusal can also have another cause the counter cannot see.
 *   `null` means *not measured* — a run JSON written before this field existed, or a synthetic
 *   `TIMEOUT_ABORT` / `CRASH` snapshot whose child JVM never reported it; `0` is a measured none.
 * @property skippedNextSectionOffers Offered NEXT SECTION hops the LLM left without an accepted
 *   `request_route` on the cycles that skipped the rule-based fallback — an acting cycle (one `no_op`
 *   is enough), a failure after a partial emission, and [TickOutcome.LLM_SILENT_ALL_MOVING]
 *   (Issue #1302, step 1 "record" of #992 F8). "Accepted" means the `request_route` tool emitted a
 *   request for that train, with any target, whatever the later apply outcome; a request the tool
 *   refused counts as skipped. See [NextSectionOfferCount]. A count, not a verdict: no decision
 *   depends on it. An LLM run is measured unless a count failed — one whose cycles all fell back
 *   skipped nothing and records `0`, but one whose count attempt threw ([TickRecord.nextSectionOffersFailed])
 *   leaves the whole group absent, and later successful counts do not rehabilitate it (PR #1408
 *   review round). `null` means *not measured* — a rule-based run, a run whose count attempt
 *   threw, a run JSON written before this field existed, or a synthetic `TIMEOUT_ABORT` / `CRASH`
 *   snapshot.
 * @property offeredNextSectionHops The NEXT SECTION hops those same cycles offered, the
 *   denominator of [skippedNextSectionOffers]; `null` exactly when it is.
 * @property skippedNextSectionOffersStandingAtSignal The part of [skippedNextSectionOffers] whose
 *   train stood at a signal (stopped, with a named signal ahead — the cycle message's "standing at
 *   signal" clause); `null` exactly when [skippedNextSectionOffers] is.
 * @property longestSkippedOfferStreakCycles The longest run of consecutive cycles in which one train's
 *   offered hop was skipped. Any cycle that does not skip that train ends the run, a fallback cycle
 *   included. Tells one train left at a STOP signal for many cycles (the #895 stall shape #992 F8
 *   names) from many trains skipped once each, which the totals cannot. `null` exactly when
 *   [skippedNextSectionOffers] is.
 * @property longestSkippedOfferStreakSimSeconds The longest such run in simulation seconds: last
 *   minus first tick sim time of the streak (a one-cycle streak is `0.0`). The longest by seconds
 *   and the longest by cycles need not be the same streak. `null` exactly when
 *   [skippedNextSectionOffers] is.
 * @property example The registered example the run ran (`shuntingLoop`, `cervenyUjezd`, ...), so the
 *   report's Performance table never pools wall time across networks (Issue #1306); `null` when the
 *   caller did not name one (a GUI run, a file before schema version 12).
 * @property processWallSeconds Wall seconds of the whole forked run as the `aiSweep` driver timed it,
 *   from launching the child JVM to its exit: JVM start, network loading, the run and its persistence
 *   (Issue #1306). The kernel-only wall is [RailwayOutcome.wallSeconds]. Present for an aborted run
 *   too (a timed-out run carries its timeout); `null` outside a sweep and in files before version 12.
 * @property modelProfile The derived Ollama tag the LLM run used, its Modelfile hash and its
 *   `num_predict` cap, read from `/api/show` at run start (Issue #1342). `null` for a run with no LLM
 *   (the rule-based arms), a synthetic `TIMEOUT_ABORT` / `CRASH` snapshot, and files before version 15.
 *   Since version 26 (Issue #1587) it also holds the declared model profile's values that [params] does not.
 * @property generationCutCycles The cycles of the run whose reply the model profile's `num_predict`
 *   cut (Ollama `done_reason == "length"`, read per cycle by `OllamaReplyObserver`), whatever their
 *   recorded outcome — the owner ruling of the #1342 review round. The no-emission cut ending shows
 *   as `timeoutNoOpByCause[THINKING_TRUNCATED]`; the counter is the structured trace for the mixed
 *   cycles the emission seal leaves behind: a command from an earlier complete reply classified
 *   their tick, and the cut still shows here. A counter, not a verdict: `0` means measured as none
 *   (the rule-based arm makes no LLM calls); `null` means *not measured* — a run JSON written
 *   before this field existed, or a synthetic `TIMEOUT_ABORT` / `CRASH` snapshot whose child JVM
 *   never reported it.
 * @property commandSource What issued the run's commands ([CommandSource], Issue #1476): the model tag of an
 *   LLM run, the script name of a scripted run, `RULE_BASED` or `NONE`. `null` only in files before schema
 *   17; [commandSourceOrDerived] maps those by arm.
 * @property countedAutomatics One counter per counted automatic without an action path, keyed by
 *   [CountedAutomatic] name, every row present (Issue #1476). `null` means *not measured*: a file before
 *   schema 17, or a synthetic `TIMEOUT_ABORT` / `CRASH` snapshot. Absent is never clean.
 * @property silentCyclesByCause The silent cycles by [SilentCycleCause] name, every cause the file's schema
 *   carries present (Issue #1476; [SilentCycleCause.carriedAt]); derived from [ticksByOutcome] and
 *   [timeoutNoOpByCause] by the table of [SilentCycleCause]. `null` in files before schema 17.
 * @property processFailure The simulation process failure that ended the run (Issue #1112): the process, the
 *   exception's simple name and message, and the model time; set exactly when [endCause] is
 *   [RunEndCause.PROCESS_FAILED]. `null` for any other run and in files before schema 18.
 * @property denialsByCode Every typed refusal by `DenialCode` name, every code present (Issue #1464); the `:core`
 *   `RunRecordJsonWriter` writes the same zero-filled keys in the same order. `null` in files before schema 19
 *   and in a synthetic `TIMEOUT_ABORT` / `CRASH` snapshot (not measured).
 * @property denialsByClass The same refusals by `DenialClass` name (`WAIT`, `REPLAN`, `NEVER`); `null` exactly
 *   when [denialsByCode] is.
 * @property denialsByCodeAndDetail The `GEOMETRICALLY_IMPOSSIBLE` refusals by reason, keyed
 *   `GEOMETRICALLY_IMPOSSIBLE/<GeometricReason>`, a denial built without a reason under
 *   `GEOMETRICALLY_IMPOSSIBLE/UNCLASSIFIED`; `null` exactly when [denialsByCode] is.
 * @property commitRefusalsByCode The commit-stage refusals by code, without `STALE_SNAPSHOT` (a pacing outcome,
 *   counted in [staleRefusals]) and `RELEASE_REFUSED` (not a refused command); `null` exactly when [denialsByCode]
 *   is.
 * @property staleRefusals The `STALE_SNAPSHOT` refusals, kept apart so the dispatcher's own defect rates stay clean;
 *   `null` exactly when [denialsByCode] is.
 * @property staleRefusalsByAuthor The `STALE_SNAPSHOT` refusals by the author of the refused command (Issue #1481),
 *   every [ActionAuthor] name present, in its order, so an `OPERATOR` SEMI_AUTO row is never counted with an LLM
 *   batch (ADR part 1 §3.2). An unattributed command has no key: the values sum to [staleRefusals] less the stale
 *   refusals of unattributed commands. `null` in files before schema 21 and exactly when [denialsByCode] is.
 * @property translationRefusalsByCode The refusals the translator decided at N (Issue #1572, stage N), by code, every
 *   [cz.vutbr.fit.interlockSim.ports.denial.DenialCode] name present in its order. A subset view: each is counted in
 *   [denialsByCode] too. A refusal decided at the drain (`STALE_SNAPSHOT`, a skipped duplicate, a held reroute
 *   replacement, the executor's refusals) is not in it. `null` in files before schema 23 and exactly when
 *   [denialsByCode] is.
 * @property translationRefusalsByAuthor The same refusals by the author of the refused command, every [ActionAuthor]
 *   name present, in its order; an unattributed command has no key. `null` alike.
 * @property operatorRejected The SEMI_AUTO rows the operator rejected, one per parent (Issue #1619): not a denial, so
 *   in no refusal count; [CleanRunRule] counts a run with one not clean. `null` in files before schema 52 and in a
 *   synthetic `TIMEOUT_ABORT` / `CRASH` snapshot.
 * @property denials One [DenialEvent] per refusal, in the recorded order; `null` exactly when [denialsByCode] is.
 * @property drainLagDnDistribution D − N of every drained routed command, in control steps: the step count (as a
 *   decimal string, ascending) to the number of commands (Issue #1482, ADR part 1 §3.2). Undrained commands have
 *   no D and are left out. `null` for a run without the routing thread (every inline arm, whose D − N is 0 by
 *   construction) and in files before schema 22.
 * @property drainLagDoDistribution D − O of the same commands, keyed alike; `null` exactly when
 *   [drainLagDnDistribution] is.
 * @property cyclesPartial Cycles with at least one command carried out and one refused at commit or one decision
 *   refused at translation, not as `STALE_SNAPSHOT`; `null` exactly when [drainLagDnDistribution] is.
 * @property cyclesRefused Cycles whose every command was refused, none as `STALE_SNAPSHOT`, a cycle refused whole at
 *   translation included (Issue #1572); `null` alike.
 * @property cyclesStale Cycles refused whole as `STALE_SNAPSHOT`; `null` alike.
 * @property cyclesUndrained Cycles the run ended with still handed over, queued or held as a SEMI_AUTO row, never
 *   drained; `null` alike.
 * @property cyclesTimedOut Cycles whose deadline hit before they completed: `timeoutNoOpByCause[DEADLINE_MISS]` plus
 *   the deadline misses after a partial emission (`cyclesFailedAfterEmissionByCause[TIMEOUT]`, Issue #1714, from
 *   schema 54); `null` alike. A cut cycle whose attempt then timed out counts under THINKING_TRUNCATED, so its
 *   deadline miss is not here.
 * @property emergencyLatencyBreaches The R9 latency breaches (Issue #1484; ADR part 1 §4): commands of the emergency
 *   channel with D − N > 1, N being the tick of their cycle; a pacing finding, like `staleRefusals`, not an engine
 *   defect. `null` exactly when [drainLagDnDistribution] is, and in files before schema 24.
 * @property commandStream The recorded command stream (Issue #1482): per drained command seq, cycle id, O, N, D,
 *   author and the command, with the replay header and the canonical railway outcome a replay must reproduce
 *   ([CommandStreamRecord]). `null` exactly when [drainLagDnDistribution] is.
 * @property trafficSeed The seed the run's traffic was built from (Issue #1641): the replay header's `seed`, the
 *   generator seed of random traffic or the disturbance seed of a timetable run; never the LLM sampling seed
 *   [RunParameters.seed]. `null` for a run with no known traffic and in files before schema 37, so a reader of saved
 *   files takes [DispatcherRunSnapshot.recordedTrafficSeed].
 * @property timetableRevision `PrahaPeakTimetable.REVISION` of a timetable run (Issue #1641); `null` for generator
 *   traffic and in files before schema 37.
 * @property timetableLevel The `PrahaPeakTimetable.Level` name of a timetable run (`PEAK`, `LEVEL_16`); `null` alike.
 * @property disturbanceRange The `DisturbanceRange` name of a timetable run (`NONE`, `NORMAL`, `LATE_AND_BUNCHED`);
 *   `null` alike. `NONE` is a timetable setting, so generator traffic is `null`, not `NONE`.
 * @property pacingRateDistribution The R10 pacing controller's applied rate (Issue #1618): recomputes (at most one
 *   per control step) per effective rate, keyed by the rate with two decimals (ascending; rates that round to one key
 *   are summed), in the form of [drainLagDnDistribution]. A
 *   wall-time-driven figure, left out of `ReplayOutcome`. `null` for a run without pacing (every arm but the LLM arm)
 *   and in files before schema 49.
 * @property secondsAtMinimumSpeed The time the applied rate was the paced minimum speed, in **simulated** seconds
 *   (machine-independent, comparable with the horizon). `null` exactly when [pacingRateDistribution] is.
 * @property ollamaReplyStats `eval_count` and the character lengths of `thinking` and `content` of the run's
 *   Ollama `/api/chat` replies, as a distribution per run and as sums per silent-cycle cause ([OllamaReplyStats],
 *   Issue #1635). `null` for a run with no LLM arm, a synthetic `TIMEOUT_ABORT` / `CRASH` snapshot, and files
 *   before schema 42.
 * @property toolSurface the tool surface the LLM was given (`V1` or `V2`, `ToolSurface`, Issue #1588), derived from
 *   the run's prompt variant; `null` for a run with no LLM arm and for files before schema 45
 * @property toolNames the exact tool names of [toolSurface], in assembly order (Issue #1588); a report never pools
 *   runs whose tool names differ: [RunReportAggregator.aggregateByArm] keys an arm's report by them (a run of an LLM
 *   arm without them counts as V1), and the Parameter Sweep cells are split by the prompt variant they derive from
 * @property maxLlmRenewalsInOneCycle the most `renew_route` commands the LLM emitted in one cycle (Issue #1639); with
 *   [actionLimitCyclesWithRenewal] it sizes the per-cycle action cap at the acceptance test. `null` for a run with
 *   no LLM arm and for files before schema 46
 * @property actionLimitCyclesWithRenewal the cycles in which the per-cycle cap refused a call
 *   (`ACTION_LIMIT_EXCEEDED`) while the LLM emitted a renewal (Issue #1639); `null` as [maxLlmRenewalsInOneCycle]
 * @property promptPartCuts the cycles whose message cut a dynamic prompt part to its token budget, by `PromptPart`
 *   name, every part with a cut rule present (`CYCLE_HISTORY`, `OUTCOME_LINES`, `TRAINS`; Issue #1637; files of
 *   schema 47 written before the history cut lack `CYCLE_HISTORY`; `YOUR_ROUTES` since schema 48, Issue #1249).
 *   `null` for a run with no LLM arm and for files before schema 47
 *
 * @see DispatcherRunRecorder
 * @see RunSnapshotStore
 * @since Issue #845 (SP2c.22 — run identity and per-run JSON persistence)
 */
@Serializable
data class DispatcherRunSnapshot(
	val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
	val runId: String,
	val arm: DispatcherArm,
	val params: RunParameters,
	val totalTicks: Long,
	/** Per-[TickOutcome] tick counts; keys are [TickOutcome] names. Must sum to [totalTicks]. */
	val ticksByOutcome: Map<String, Long>,
	/** Per-[TimeoutNoOpCause] counts; keys are [TimeoutNoOpCause] names. */
	val timeoutNoOpByCause: Map<String, Long>,
	val llmSuccessRate: Double,
	/**
	 * Defaults to [llmSuccessRate] so a decoded pre-#927 (schema version < 6) snapshot — whose
	 * `ticksByOutcome` cannot contain [TickOutcome.LLM_SILENT_NONACTIONABLE] because that outcome
	 * did not exist yet — decodes to the exact value it would have computed had the field always
	 * existed: with zero such ticks, [actionableTickRate]'s numerator and denominator collapse to
	 * [llmSuccessRate]'s own. See this property's own KDoc above for the full contract.
	 */
	val actionableTickRate: Double = llmSuccessRate,
	val noOpRate: Double,
	val invalidOutputRate: Double,
	val repairSuccessRate: Double,
	val emittedByActionType: Map<String, Long>,
	/** Pre-queue rejection counts; keys are [RejectionCode] names. */
	val rejectionsByCode: Map<String, Long>,
	/** Apply-time failure counts; keys are [ApplyFailureCode] names. */
	val applyFailuresByCode: Map<String, Long>,
	val validAt1: Double,
	val correctAt1: Double?,
	val oracleAgreementAt1: Double?,
	val latencyP50Ms: Long? = null,
	val latencyP95Ms: Long? = null,
	val latencyMaxMs: Long? = null,
	/** Count of actions per [ActionAuthor]; keys are [ActionAuthor] names. */
	val actionsByAuthor: Map<String, Long>,
	val unattributedApplies: Long,
	val terminalFallbackEngaged: Boolean,
	val terminalFallbackTickIndex: Long?,
	val c7Clean: Boolean,
	val completedNaturally: Boolean,
	val endCause: RunEndCause?,
	val railwayOutcome: RailwayOutcome = RailwayOutcome.UNMEASURED,
	val loggedFatalSimExceptionCount: Long? = null,
	val loggedFatalSimExceptionFirstMessage: String? = null,
	val circuitBreakerState: LlmCircuitBreaker.State? = null,
	val circuitBreakerTotalSkips: Long? = null,
	val circuitBreakerOpenCount: Long? = null,
	val staleOriginRefusalsAfterSilentCycle: Long? = null,
	val skippedNextSectionOffers: Long? = null,
	val offeredNextSectionHops: Long? = null,
	val skippedNextSectionOffersStandingAtSignal: Long? = null,
	val longestSkippedOfferStreakCycles: Long? = null,
	val longestSkippedOfferStreakSimSeconds: Double? = null,
	val example: String? = null,
	val processWallSeconds: Double? = null,
	val modelProfile: ModelProfileRecord? = null,
	val generationCutCycles: Long? = null,
	val commandSource: CommandSource? = null,
	val countedAutomatics: Map<String, Long>? = null,
	val silentCyclesByCause: Map<String, Long>? = null,
	val processFailure: ProcessFailure? = null,
	val denialsByCode: Map<String, Long>? = null,
	val denialsByClass: Map<String, Long>? = null,
	val denialsByCodeAndDetail: Map<String, Long>? = null,
	val commitRefusalsByCode: Map<String, Long>? = null,
	val staleRefusals: Long? = null,
	val staleRefusalsByAuthor: Map<String, Long>? = null,
	val translationRefusalsByCode: Map<String, Long>? = null,
	val translationRefusalsByAuthor: Map<String, Long>? = null,
	val operatorRejected: Long? = null,
	val operatorApproved: Long? = null,
	val operatorExpired: Long? = null,
	val operatorApprovedStale: Long? = null,
	val operatorExpiredStale: Long? = null,
	val denials: List<DenialEvent>? = null,
	val drainLagDnDistribution: Map<String, Long>? = null,
	val drainLagDoDistribution: Map<String, Long>? = null,
	val cyclesPartial: Long? = null,
	val cyclesRefused: Long? = null,
	val cyclesStale: Long? = null,
	val cyclesUndrained: Long? = null,
	val cyclesTimedOut: Long? = null,
	val emergencyLatencyBreaches: Long? = null,
	val commandStream: CommandStreamRecord? = null,
	val trafficSeed: Long? = null,
	val timetableRevision: Int? = null,
	val timetableLevel: String? = null,
	val disturbanceRange: String? = null,
	val ollamaReplyStats: OllamaReplyStats? = null,
	/**
	 * The join bound in seconds when the join of the dispatcher thread at the run's end timed out (Issue #1586,
	 * schema 44): a detail of [endCause] that never replaces it. `null` when the join completed or the run had no
	 * dispatcher thread.
	 */
	val dispatcherJoinTimeoutSeconds: Double? = null,
	val toolSurface: String? = null,
	val toolNames: List<String>? = null,
	val maxLlmRenewalsInOneCycle: Long? = null,
	val actionLimitCyclesWithRenewal: Long? = null,
	val promptPartCuts: Map<String, Long>? = null,
	val pacingRateDistribution: Map<String, Long>? = null,
	val secondsAtMinimumSpeed: Double? = null,
	/**
	 * The FATAL `SimulationException` log events the run counted from inside the run (Issue #1625, schema
	 * 50): `RunFatalCapture` of `:desktop-ui`, a run-scoped Logback appender over
	 * [cz.vutbr.fit.interlockSim.dispatcher.sweep.FatalExceptionScanner.FATAL_MARKER_PATTERN], counting until the run
	 * JSON is written. Kept apart from [loggedFatalSimExceptionCount], the `aiSweep` log scan, so the sweep report can
	 * show a run whose two counts differ. `null` means not measured (a native `fast-sim` run, a run whose capture never
	 * started, an `aiSweep` synthetic record), never zero.
	 */
	val capturedFatalSimExceptionCount: Long? = null,
	/** The first text that [capturedFatalSimExceptionCount] matched, trimmed; `null` when that is `null` or `0`. */
	val capturedFatalSimExceptionFirstMessage: String? = null,
	/**
	 * The commands handed over to the routing thread and not yet taken, sampled once per control step just before
	 * the drain (Issue #1624, schema 51): the depth (as a string, increasing) to the count of steps that
	 * saw it, in the form of [drainLagDnDistribution]. `null` for a run without the routing thread. Not
	 * replay-comparable: it depends on when the routing thread takes a batch (wall-clock thread timing), and a replay
	 * has no routing thread.
	 */
	val queueDepthHighDistribution: Map<String, Long>? = null,
	/**
	 * The commands each control step's drain took from the low-level queue, read inside the drain's critical section
	 * (Issue #1624, review thread 2), keyed like [queueDepthHighDistribution]; the emergency queue is not counted.
	 * Replay-comparable: a replay's drains take what its recording's drains took. `null` for a run without the
	 * routing thread.
	 */
	val queueDepthLowDistribution: Map<String, Long>? = null,
	/**
	 * The largest age in control steps (D − O) of the oldest waiting batch over the run's samples (Issue #1624): of
	 * the high hand-off's oldest batch at the sample and of the oldest batch the step's drain took; `0` when no batch
	 * ever waited at a sample. Not replay-comparable, because its high part is not. `null` for a run without the
	 * routing thread.
	 */
	val queueOldestAgeMax: Long? = null,
	/**
	 * The LLM cycles that failed after a partial emission, by the [SilentCycleCause] of the failure (Issue #1714,
	 * schema 54; F2 of the #1630 findings ruling): every key of [SilentCycleCause.FAILED_AFTER_EMISSION], a measured zero
	 * included. Such a cycle keeps the outcome its emissions classify ([TickOutcome.LLM_ACTIONS],
	 * [TickOutcome.LLM_NO_OP] or [TickOutcome.TIMEOUT_WITH_EMERGENCY], the #1058 ruling), so it is in no
	 * [silentCyclesByCause] key; [cyclesTimedOut] counts its deadline miss and [llmSuccessRate] does not count it as a
	 * success. `null` for an arm without an LLM and in files before schema 54.
	 */
	val cyclesFailedAfterEmissionByCause: Map<String, Long>? = null,
	/**
	 * The `java.runtime.version` of the JVM that ran the run (Issue #1823). Run identity for reading a result, not a
	 * parameter: it neither splits report cells nor enters the replay header. `null` for a native run, for the
	 * snapshot the sweep driver writes for a child JVM it had to stop, and for files before schema 56.
	 */
	val javaRuntimeVersion: String? = null
) {
	/**
	 * The traffic seed the run recorded, wherever its file recorded it (Issue #1792): [trafficSeed], or - for a file
	 * before schema 37 - the replay header's seed of [commandStream] (a dispatcher run recorded it there before the key
	 * existed; a rule-based arm recorded neither). Read this, not [trafficSeed]. Derived, so it is no run JSON key.
	 */
	val recordedTrafficSeed: Long?
		get() = trafficSeed ?: commandStream?.header?.seed

	companion object {
		/**
		 * Current JSON schema version. Increment on breaking field changes.
		 *
		 * - **1** — SP2c.22 (#845), the original run-identity schema.
		 * - **2** — SP2c.11 (#834), added [railwayOutcome].
		 * - **3** — measurement-integrity fix for #834's C2 condition, added
		 *   [loggedFatalSimExceptionCount] and [loggedFatalSimExceptionFirstMessage] (under the
		 *   now-superseded names `fatalExceptionCount` / `fatalExceptionFirstMessage`).
		 * - **4** — Issue #909, added [RunEndCause.TERMINATED_EARLY] to distinguish a
		 *   simulation event-queue drain (deadlock) from a wall-clock TIMEOUT_ABORT.
		 *   Old run JSONs that stored `"endCause": "TIMEOUT_ABORT"` for a
		 *   [RunOutcome.TERMINATED_EARLY] headless run remain decodable: the enum value
		 *   still exists in [RunEndCause]. They will continue to report `completedNaturally
		 *   = false`, which is the correct gate behaviour.
		 * - **5** — Issue #913, renamed `fatalExceptionCount` →
		 *   [loggedFatalSimExceptionCount] and `fatalExceptionFirstMessage` →
		 *   [loggedFatalSimExceptionFirstMessage] to accurately describe what the scanner
		 *   detects (any FATAL SimulationException occurrence in the log — caught-and-logged
		 *   or uncaught-and-printed — not specifically absorbed/uncaught ones). Runs written
		 *   under versions 3/4 that stored `fatalExceptionCount` will decode with
		 *   [loggedFatalSimExceptionCount] = `null` (not measured), which is the honest
		 *   value: the old field name is not read by the new code.
		 * - **6** — Issue #927, added [actionableTickRate] alongside [llmSuccessRate]. A
		 *   genuinely non-actionable silent tick ([TickOutcome.LLM_SILENT_NONACTIONABLE]) is
		 *   excluded from the new [actionableTickRate]'s denominator instead of counting as a
		 *   dispatch failure; [llmSuccessRate]'s own denominator is unchanged (it still counts
		 *   every tick). Runs written under versions 1-5 predate that outcome entirely, so their
		 *   `ticksByOutcome` never contains it and [actionableTickRate] defaults to
		 *   [llmSuccessRate] on decode — the value it would have computed anyway, since that
		 *   outcome's count is structurally zero in that data.
		 * - **7** — Issue #930, added [RunEndCause.STARVED] for a run that reached its end time
		 *   with nothing achieved on the railway. No field changed shape, so every version 1-6
		 *   file still decodes exactly as before. Runs written under those versions recorded a
		 *   starved run as [RunEndCause.NATURAL_COMPLETION] and will keep reporting
		 *   `completedNaturally = true`; that is what the old code measured, and rewriting it
		 *   on decode would invent a verdict nobody made.
		 * - **8** — Issue #1074, added [circuitBreakerState], [circuitBreakerTotalSkips], and
		 *   [circuitBreakerOpenCount] so a rule-fallback tick caused by an OPEN circuit breaker can
		 *   be distinguished from a completed LLM attempt that genuinely failed. The fields default
		 *   to `null`, preserving the fact that older JSON did not record breaker statistics.
		 * - **9** — Issue #988, `LLM_SILENT_ALL_MOVING` tick outcome. [ticksByOutcome] is keyed by
		 *   enum name, so no field changed shape and every version 1-8 file still decodes. Those
		 *   runs scored the same ticks as [TickOutcome.LLM_SILENT_NONACTIONABLE]
		 *   (the only outcome possible with `RuleBasedDispatcher` as the fallback), so their rates
		 *   are not comparable.
		 * - **10** — Issue #1280, added [RailwayOutcome.unresolvedAtRunEnd] and took the
		 *   contentions still open at run end out of [RailwayOutcome.conflicts], which now counts
		 *   only the double-bookings caught while the run was live. The new field defaults to
		 *   `null`, so every version 1-9 file still decodes, with the figure absent. Their
		 *   `conflicts` counted both and is kept as stored: on a run cut off at its end time with
		 *   trains still queued it is higher than a version-10 run's for the same railway, so the
		 *   two are not comparable on that column.
		 * - **11** — Issue #1365, added [staleOriginRefusalsAfterSilentCycle]. It defaults to
		 *   `null`, so every version 1-10 file still decodes, with the count absent (not measured).
		 * - **11** (continued) — Issue #676 (Goal 6 SP5), [railwayOutcome] is filled from the run record of `:core`
		 *   for every harness and persists its figures: wrong exits, unfinished journeys, refused
		 *   reservations and entry failures by kind, the stall, expiries and sweeper releases by kind,
		 *   capacity shown versus topology, end time and the end classification. Every new field
		 *   defaults to `null`, so every version 1-10 file still decodes, with them absent. The row
		 *   figures now come from the run record too, which changes what four of them count; each is
		 *   not comparable across versions 10 and 11:
		 *   [RailwayOutcome.trainsEntered] counts trains queued at their entry InOut, not trains
		 *   admitted; [RailwayOutcome.trainsExited] counts the front reaching the InOut, where the
		 *   loop counted a tick later (one train more at a cutoff); [RailwayOutcome.maxConcurrentTrains]
		 *   is the peak of admitted trains not yet at an exit, not the size of the loop's approved
		 *   list; [RailwayOutcome.failedReservations] counts the refusals the metrics saw as events
		 *   instead of the `ShuntingLoop` counter. In version 10 and older files those figures were
		 *   `null` for a non-`ShuntingLoop` run. The arm vocabulary gained
		 *   [DispatcherArm.NO_DISPATCHER] for runs that wired no dispatcher at all.
		 * - **12** — Issue #1302, added [skippedNextSectionOffers], [offeredNextSectionHops],
		 *   [skippedNextSectionOffersStandingAtSignal], [longestSkippedOfferStreakCycles] and
		 *   [longestSkippedOfferStreakSimSeconds]. All default to `null`, so every version 1-11 file
		 *   still decodes, with the figures absent.
		 * - **13** — Issue #1306 (Goal 6 SP8), [railwayOutcome] gained the run record's performance row
		 *   ([RailwayOutcome.wallSeconds], [RailwayOutcome.simulationSeconds],
		 *   [RailwayOutcome.realTimeRatio], [RailwayOutcome.routeSearchBudgetExceeded],
		 *   [RailwayOutcome.reservePathCalls]) and the snapshot gained [example] and
		 *   [processWallSeconds]. Every new field
		 *   defaults to `null`, so every version 1-12 file still decodes, with them absent; no existing
		 *   field changed meaning.
		 * - **14** — Issue #1457 (Goal 9B SP3.2), [railwayOutcome] gained
		 *   [RailwayOutcome.refusedEntriesAtRunEnd]: the trains a non-contiguous entry refusal kept
		 *   waiting at their InOut to the end of the run, which used to end the run with a FATAL
		 *   `SimulationException` instead. It defaults to `null`, so every version 1-13 file still
		 *   decodes, with it absent (not measured).
		 * - **15** — Issue #1342, added [modelProfile] (the derived Ollama tag, the SHA-256 of its
		 *   Modelfile and its `num_predict`) and the [TimeoutNoOpCause.THINKING_TRUNCATED] key of
		 *   [timeoutNoOpByCause], counting cycles whose generation the cap cut. [modelProfile]
		 *   defaults to `null`, so every version 1-14 file still decodes, with it absent; their
		 *   cause map lacks the new key, which means not measured — older runs could not see a cut
		 *   generation, so a cut there ended as a silent cycle, a failure or a fallback.
		 * - **16** — Issue #1342 (the owner ruling of the 2026-11-27 review round), added
		 *   [generationCutCycles]: the cycles a cut generation hit, whatever the tick outcome their
		 *   emissions classified. It defaults to `null`, so every version 1-15 file still decodes,
		 *   with it absent (not measured) — the cuts before it shipped are only named in the cause
		 *   map above, and only for their no-emission endings.
		 *
		 * - **17** — Issue #1476 (Goal 9B SP5.3), the clean-run rule ([CleanRunRule]). [ActionAuthor] gained
		 *   `EXPIRY`, `ORPHAN_SWEEP`, `EMERGENCY_SYSTEM` and `WATCHDOG`; the snapshot gained [commandSource],
		 *   [countedAutomatics] (one counter per counted automatic without an action path, rows C1-C6, C13
		 *   and C14 of #1475) and [silentCyclesByCause]; [actionsByAuthor] now also holds the counted
		 *   automatics under their authors. The expiry and sweeper acts are counted once per episode on its
		 *   first state-changing call, so they can differ from [RailwayOutcome]'s release counts, which keep
		 *   their meaning. The unattributed-action counter keeps its key, [unattributedApplies]. Every new
		 *   field defaults to `null`, so every version 1-16 file still decodes, with them absent; such a file
		 *   is never clean, and [commandSourceOrDerived] gives its source by arm.
		 *
		 * - **18** — Issue #1112, a process failure ends the run: [RunEndCause] gained
		 *   [RunEndCause.PROCESS_FAILED] (a simulation process died; the main process's death, recorded as
		 *   [RunEndCause.TERMINATED_EARLY] before, is one case) and [RunEndCause.ENGINE_RETRY_BOUND] (the kernel's
		 *   integration retry bound, kDisco#85), and the snapshot gained [processFailure]. It defaults to `null`,
		 *   so every version 1-17 file still decodes, with it absent. A version 1-17 run in which a non-main
		 *   process died ran on without it and recorded an ordinary end cause, so those runs are not comparable
		 *   with version 18 ones on any failed run.
		 *
		 * - **19** — Issue #1464 (Goal 9B SP3.9), typed denials. The snapshot gained [denialsByCode],
		 *   [denialsByClass], [denialsByCodeAndDetail], [commitRefusalsByCode], [staleRefusals] and the [denials]
		 *   event array; the codes `ROUTE_SEARCH_INCONCLUSIVE`, `PRECONDITION_CHANGED`, `STALE_SNAPSHOT`,
		 *   `RELEASE_REFUSED`, `UNRESOLVED_TRAIN`, `TARGET_NOT_TOWARD_OWN_EXIT`, `HOLDING_FOR_OWN_EXIT`,
		 *   `AMBIGUOUS_TARGET`, `CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN` and `HOLD_CONFLICTS_WITH_ROUTE` appear only in those
		 *   keys (each counts zero until its producer lands). [rejectionsByCode] and [applyFailuresByCode] keep
		 *   exactly the schema-13 names minus `CONDITION_FAILED`, which is deleted; the typed decoders skip it in
		 *   older files. Two legacy counts narrow: `DROPPED_INVALID` no longer counts the port's unknown-train
		 *   refusal (now `UNRESOLVED_TRAIN`); `NO_ROUTE_EXISTS` no longer counts an over-budget search (now
		 *   `ROUTE_SEARCH_INCONCLUSIVE`; no shipped network reaches the budget). Every new field defaults to `null`,
		 *   so every version 1-18 file still decodes, with them absent.
		 *
		 * - Version 20 (Issue #1485), the run watchdog: [RunEndCause] gained [RunEndCause.ENGINE_STALLED]
		 *   (trigger 1, engine liveness) and [RunEndCause.DISPATCHER_IDLE] (trigger 2, idle work), both
		 *   aborted and never clean. A watchdog stop is the `WATCHDOG` author's one act, under the
		 *   `WATCHDOG_STOP` row of [countedAutomatics]. No field was added, so every older file still
		 *   decodes; an older run that a silent model left idle recorded [RunEndCause.STARVED] instead.
		 *
		 * - Version 21 (Issue #1481), the routing thread of the LLM arm: the snapshot gained [staleRefusalsByAuthor],
		 *   the first producer of `STALE_SNAPSHOT` refusals being the off-thread command path. It defaults to `null`,
		 *   so every version 1-20 file still decodes, with it absent; no older run could be refused as stale.
		 *
		 * - Version 22 (Issue #1482), record and replay of the high-level command stream: the snapshot gained
		 *   [drainLagDnDistribution], [drainLagDoDistribution], the cycle counters [cyclesPartial], [cyclesRefused],
		 *   [cyclesStale], [cyclesUndrained] and [cyclesTimedOut], and [commandStream]. All default to `null`, so every
		 *   version 1-21 file still decodes, with them absent; a run without the routing thread writes them `null` too.
		 *
		 * - Version 23 (Issue #1572), one outcome per parent command: the snapshot gained [translationRefusalsByCode]
		 *   and [translationRefusalsByAuthor]. A skipped duplicate route is now a `ROUTE_ALREADY_HELD_TO_SAME_TARGET`
		 *   denial, recorded under that code in the command stream, and a cycle refused at translation counts in
		 *   [cyclesRefused] or [cyclesPartial]. Both new keys default to `null`, so every version 1-22 file still
		 *   decodes; a replay refuses a version 22 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 24 (Issue #1484), the emergency channel: the snapshot gained [emergencyLatencyBreaches], the
		 *   [ticksByOutcome] key `TIMEOUT_WITH_EMERGENCY` (`TickOutcome.TIMEOUT_WITH_EMERGENCY`), and the command
		 *   stream gained `emergencyPostedTick` (P) and the command of `EMERGENCY_SYSTEM`, recorded with no parent
		 *   (`parentSeq` and `command` `null`). The new key defaults to `null`, so every version 1-23 file still
		 *   decodes; a replay refuses a version 23 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 25 (Issue #1590), the planned stops of a timetable: [RailwayOutcome] gained
		 *   [RailwayOutcome.stationTrackUses] (per train the planned and the used station track) and
		 *   [RailwayOutcome.stationTrackDeviations], and the typed denials gained the code `TRAIN_DWELLING`. Both keys
		 *   default to `null`, so every version 1-24 file still decodes; a replay refuses a version 24 recording
		 *   (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 26 (Issue #1587), the declared model profile: [modelProfile] gained the profile values
		 *   `RunParameters` does not hold (`profileId`, `think`, `numCtx`, `toolMode`, `maxAgentIterations`,
		 *   `expectedP95CycleLatencySeconds`, `idleBoundSimSeconds`, `warningLeadTimeSimSeconds`), `profileMatch` and
		 *   `profileOverrides`. All default to `null`, so every version 1-25 file still decodes; a replay refuses a
		 *   version 25 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 36 (Issue #1645), the retry caps:
		 *   [RailwayOutcome] gained [RailwayOutcome.entryAttemptsByTrain] (the entry attempts each train used, keyed
		 *   by its run ordinal `T<n>`) and [RailwayOutcome.capHits] (the trains that reached a count bound, with the
		 *   bound). Both default to `null`, so an older file decodes and reads them as not recorded; a replay refuses
		 *   a version 26 recording (`ReplayHeader`, schema mismatch).
		 * - Version 37 (Issue #1641), the
		 *   traffic identity: [trafficSeed], [timetableRevision], [timetableLevel] and [disturbanceRange]. All four
		 *   default to `null`, so an older file decodes and reads them as not recorded; a replay refuses a version 36
		 *   recording (`ReplayHeader`, schema mismatch).
		 * - Version 38 (Issue #1640), the capacity per through route:
		 *   [RailwayOutcome] gained [RailwayOutcome.throughRouteCapacityUsed] (per timetable pair `entry>exit` the
		 *   trains used, the usable and the passenger-stop capacity). It defaults to `null`, so an older file decodes
		 *   and reads it as not recorded; a replay refuses a version 37 recording (`ReplayHeader`, schema mismatch).
		 * - Version 39 (Issue #1589),
		 *   the route renewal: [RailwayOutcome] gained [RailwayOutcome.routeRenewals],
		 *   [RailwayOutcome.maxRenewalsOfOneRoute] and [RailwayOutcome.longestRenewedRouteUnenteredSeconds]. They
		 *   default to `null`, so an older file decodes and reads them as not recorded; a replay refuses a version 38
		 *   recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 40 (Issue #1627), the refused-entry waits:
		 *   [RailwayOutcome] gained [RailwayOutcome.refusedEntryWaits] and
		 *   [RailwayOutcome.longestRefusedEntryWaitSeconds]. They default to `null`, so every version 1-39 file
		 *   still decodes, with them absent; a replay refuses a version 39 recording
		 *   (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 41 (Issue #1413), no rule fallback in the LLM
		 *   runtime: [silentCyclesByCause] gained the keys
		 *   `EXCEPTION` and `BREAKER_OPEN` (`SilentCycleCause`), and [timeoutNoOpByCause] the key `CIRCUIT_OPEN`
		 *   (`TimeoutNoOpCause.CIRCUIT_OPEN`, an open-breaker skip). `RULE_FALLBACK` and `LLM_SILENT_NONACTIONABLE`
		 *   keep their keys but have no producer in an LLM run any more; `LLM_EXCEPTION` gained one. Every version
		 *   1-40 file still decodes, and [CleanRunRule] requires the new cause keys only from this version on.
		 *
		 * - Version 42 (Issue #1635, SP11.5), the silent-cycle causes SP11 needs: [silentCyclesByCause] gained
		 *   `NO_TOOL_CALL`, `PARSE_ERROR`, `TRANSPORT` and `ITERATIONS_EXHAUSTED` and no longer carries `EMPTY_PLAN`
		 *   (still read from older files); [timeoutNoOpByCause] gained `NO_TOOL_CALL`, `TRANSPORT` and
		 *   `ITERATIONS_EXHAUSTED`, and `EMPTY_UNPARSEABLE` holds only an unparseable reply now. New [ollamaReplyStats]:
		 *   `eval_count` and the thinking and content lengths of the run's `/api/chat` replies. Every version 1-41
		 *   file still decodes, and [CleanRunRule] judges each file by the cause keys of its own schema.
		 *
		 * - Version 43 (Issue #1585), the dispatcher failure bound: [endCause] gained
		 *   [RunEndCause.DISPATCHER_FAILURE_BOUND], a run the failure bound of the dispatcher thread or the routing
		 *   thread ended (`WatchdogStopCause.DISPATCHER_FAILURE_BOUND`); like the watchdog's causes it is the
		 *   `WATCHDOG` author's one act under the `WATCHDOG_STOP` row. No field was added, so every version 1-42
		 *   file still decodes; a replay refuses a version 42 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 44 (Issue #1586), the join of the dispatcher thread: added
		 *   [dispatcherJoinTimeoutSeconds], the join bound when the join at the run's end timed out, `null` when it
		 *   completed or the run had no dispatcher thread. A nullable field with a default, so every version 1-43
		 *   file still decodes; a replay refuses a version 43 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 45 (Issue #1588), the versioned tool surface: the snapshot gained [toolSurface] and
		 *   [toolNames]. Both default to `null`, so every version 1-44 file still decodes; a replay refuses a
		 *   version 44 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 46 (Issue #1639), the per-cycle renewal figures: the snapshot gained [maxLlmRenewalsInOneCycle]
		 *   and [actionLimitCyclesWithRenewal]. Both default to `null`, so every version 1-45 file still decodes; a
		 *   replay refuses a version 45 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 47 (Issue #1637), prompt tokens and the prompt budget: [ollamaReplyStats] gained
		 *   `promptEvalCount` (p50, p95, max of `prompt_eval_count`), `contextShiftCalls` and `maxPromptPlusEvalCount`,
		 *   and the snapshot gained [promptPartCuts]. All default to `null`, so every version 1-46 file still decodes;
		 *   a replay refuses a version 46 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 48 (Issue #1249), the YOUR ROUTES block of the V2 cycle message: [promptPartCuts] gained the key
		 *   `YOUR_ROUTES`. Every version 1-47 file still decodes (the map simply lacks the key); a replay refuses a
		 *   version 47 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 49 (Issue #1618), the R10 pacing controller: added [pacingRateDistribution] and
		 *   [secondsAtMinimumSpeed], `null` for a run without pacing, and [modelProfile] gained the profile's
		 *   `minimumPacedSpeed`. Nullable fields with defaults, so every version 1-48 file still decodes; a replay
		 *   refuses a version 48 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 50 (Issue #1625), the in-run FATAL capture: added [capturedFatalSimExceptionCount] and
		 *   [capturedFatalSimExceptionFirstMessage], written by every JVM run that writes a run JSON (the `sim` mode
		 *   included since owner ruling R39) and `null` from a native `fast-sim` run. Nullable fields with defaults, so
		 *   every version 1-49 file still decodes; a replay refuses a version 49 recording (`ReplayHeader`, schema
		 *   mismatch).
		 *
		 * - Version 51 (Issue #1624), the dispatcher queue depths: added [queueDepthHighDistribution],
		 *   [queueDepthLowDistribution] and [queueOldestAgeMax], filled for a run with the routing thread and `null`
		 *   otherwise (every rule-based and native run). Nullable fields with defaults, so every version 1-50 file still
		 *   decodes; a replay refuses a version 50 recording (`ReplayHeader`, schema mismatch).
		 *
		 * - Version 52 (Issue #1619), the SEMI_AUTO row: added [operatorRejected],
		 *   the rows the operator rejected, written for every run (0 without a SEMI_AUTO reject); the `OPERATOR` part
		 *   of [staleRefusalsByAuthor] gains its producer (a row refused `STALE_SNAPSHOT`). A nullable field with a
		 *   default, so every version 1-51 file still decodes; a replay refuses a version 51 recording (`ReplayHeader`,
		 *   schema mismatch).
		 *
		 * - Version 53 (Issue #1616), the R40 count: [RailwayOutcome] gained
		 *   [RailwayOutcome.conflictOverlaps], written by every run that wired the count (every arm that writes a run
		 *   JSON, the native `fast-sim` run included) and `null` otherwise. A nullable field with a default, so every
		 *   version 1-52 file still decodes. A replay accepts a version 52 recording (from
		 *   `RunRecordJsonWriter.REPLAYABLE_OLDER_SCHEMA_VERSION` on, `ReplayHeader`), because this bump only adds the
		 *   figure, and the replay comparison takes a recording without the figure as not recorded.
		 *
		 * - Version 54 (Issue #1714), failures after a partial emission: added
		 *   [cyclesFailedAfterEmissionByCause], filled for an LLM arm and `null` otherwise; [cyclesTimedOut] now counts
		 *   the deadline misses after a partial emission too, and [llmSuccessRate] and [actionableTickRate] no longer
		 *   count those cycles as successes. A nullable field with a default, so every version 1-53 file still decodes;
		 *   a replay accepts a version 53 (and 52) recording, since none of these is a figure the replay compares.
		 *
		 * - Version 55 (Issue #1729, F6), the operator row counts: added
		 *   [operatorApproved], [operatorExpired], [operatorApprovedStale] and [operatorExpiredStale], written for every
		 *   run (0 without a SEMI_AUTO row). Author `OPERATOR` covers a row the operator approved and one a drain took
		 *   past K unapproved, so `actionsByAuthor` and `staleRefusalsByAuthor` cannot judge one step of the QA script;
		 *   these four split them (with [operatorRejected] the three fates of a row). Nullable fields with defaults, so
		 *   every version 1-54 file still decodes; a replay accepts a version 54 (and 53, 52) recording, since none of
		 *   these is a figure the replay compares.
		 *
		 * - Version 56 (Issue #1823), the Java runtime: added [javaRuntimeVersion], written by every JVM run and
		 *   `null` from a native run and in the sweep's snapshot of a stopped child. A nullable field with a default,
		 *   so every version 1-55 file still decodes; a replay accepts a version 55 (to 52) recording, since the
		 *   replay does not compare it.
		 *
		 * A bump also changes `RunRecordJsonWriter.SCHEMA_VERSION` (`:core`) and its keys (Issue #1327).
		 */
		const val CURRENT_SCHEMA_VERSION: Int = 56

		/** Schema version that introduced [javaRuntimeVersion] (Issue #1823). Pinned: the #1485 renumbering recipe. */
		const val SCHEMA_VERSION_INTRODUCING_JAVA_RUNTIME_VERSION: Int = 56

		/**
		 * Schema version that introduced [operatorApproved] and its three companions (Issue #1729).
		 * Pinned: the renumbering recipe of the #1485 ruling.
		 */
		const val SCHEMA_VERSION_INTRODUCING_OPERATOR_ROW_COUNTS: Int = 55

		/**
		 * Schema version that introduced [cyclesFailedAfterEmissionByCause] (Issue #1714). Pinned: the
		 * renumbering recipe of the #1485 ruling.
		 */
		const val SCHEMA_VERSION_INTRODUCING_FAILED_AFTER_EMISSION: Int = 54

		/**
		 * Schema version that introduced [RailwayOutcome.conflictOverlaps], the R40 count (Issue #1616).
		 * Pinned: the renumbering recipe of the #1485 ruling.
		 */
		const val SCHEMA_VERSION_INTRODUCING_CONFLICT_OVERLAPS: Int = 53

		/**
		 * Schema version that introduced [operatorRejected] (Issue #1619). Pinned: [CleanRunRule] requires the key from
		 * this schema on, so a file of an older schema without it is still judged.
		 */
		const val SCHEMA_VERSION_INTRODUCING_OPERATOR_REJECTED: Int = 52

		/**
		 * Schema version that introduced [queueDepthHighDistribution], [queueDepthLowDistribution] and
		 * [queueOldestAgeMax] (Issue #1624). Pinned, in the style of [SCHEMA_VERSION_INTRODUCING_FATAL_CAPTURE].
		 */
		const val SCHEMA_VERSION_INTRODUCING_QUEUE_DEPTHS: Int = 51

		/**
		 * Schema version that introduced the prompt-token figures of [ollamaReplyStats] and [promptPartCuts]
		 * (Issue #1637). Pinned, in the style of [SCHEMA_VERSION_INTRODUCING_RENEWAL_CYCLES].
		 */
		const val SCHEMA_VERSION_INTRODUCING_PROMPT_BUDGET: Int = 47

		/**
		 * Schema version that added `YOUR_ROUTES` to [promptPartCuts] (Issue #1249). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_PROMPT_BUDGET].
		 */
		const val SCHEMA_VERSION_INTRODUCING_YOUR_ROUTES: Int = 48

		/**
		 * Schema version that introduced [pacingRateDistribution] and [secondsAtMinimumSpeed] (Issue #1618). Pinned,
		 * in the style of [SCHEMA_VERSION_INTRODUCING_YOUR_ROUTES].
		 */
		const val SCHEMA_VERSION_INTRODUCING_PACING: Int = 49

		/**
		 * Schema version that introduced [capturedFatalSimExceptionCount] (Issue #1625). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_PACING].
		 */
		const val SCHEMA_VERSION_INTRODUCING_FATAL_CAPTURE: Int = 50

		/**
		 * Schema version that introduced [maxLlmRenewalsInOneCycle] and [actionLimitCyclesWithRenewal] (Issue #1639).
		 * Pinned, in the style of [SCHEMA_VERSION_INTRODUCING_TOOL_SURFACE].
		 */
		const val SCHEMA_VERSION_INTRODUCING_RENEWAL_CYCLES: Int = 46

		/**
		 * Schema version that introduced [toolSurface] and [toolNames] (Issue #1588). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_JOIN_TIMEOUT].
		 */
		const val SCHEMA_VERSION_INTRODUCING_TOOL_SURFACE: Int = 45

		/**
		 * Schema version that introduced [dispatcherJoinTimeoutSeconds] (Issue #1586). Pinned, in the
		 * style of [SCHEMA_VERSION_INTRODUCING_FAILURE_BOUND].
		 */
		const val SCHEMA_VERSION_INTRODUCING_JOIN_TIMEOUT: Int = 44

		/**
		 * Schema version that introduced [RunEndCause.DISPATCHER_FAILURE_BOUND] (Issue #1585). Pinned,
		 * in the style of [SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES].
		 */
		const val SCHEMA_VERSION_INTRODUCING_FAILURE_BOUND: Int = 43

		/**
		 * Schema version that introduced the SP11 silent-cycle causes and retired `EMPTY_PLAN` (Issue #1635), and
		 * [ollamaReplyStats]. Pinned, in the style of [SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES].
		 */
		const val SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES: Int = 42

		/**
		 * Schema version that introduced the silent-cycle causes `EXCEPTION` and `BREAKER_OPEN` and the
		 * `CIRCUIT_OPEN` timeout cause (Issue #1413). Pinned, in the
		 * style of [SCHEMA_VERSION_INTRODUCING_EMERGENCY_CHANNEL], so a later bump does not move it.
		 */
		const val SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES: Int = 41

		/**
		 * Schema version that introduced the refused-entry waits of [RailwayOutcome] (Issue #1627). Pinned, in
		 * the style of [SCHEMA_VERSION_INTRODUCING_ROUTE_RENEWALS].
		 */
		const val SCHEMA_VERSION_INTRODUCING_REFUSED_ENTRY_WAITS: Int = 40

		/**
		 * Schema version that introduced [RailwayOutcome.throughRouteCapacityUsed] (Issue #1640). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_TRAFFIC_IDENTITY].
		 */
		const val SCHEMA_VERSION_INTRODUCING_THROUGH_ROUTE_CAPACITY: Int = 38

		/**
		 * Schema version that introduced [trafficSeed], [timetableRevision], [timetableLevel] and [disturbanceRange]
		 * (Issue #1641). Pinned, in the style of [SCHEMA_VERSION_INTRODUCING_RETRY_CAPS].
		 */
		const val SCHEMA_VERSION_INTRODUCING_TRAFFIC_IDENTITY: Int = 37

		/**
		 * Schema version that introduced [RailwayOutcome.entryAttemptsByTrain] and [RailwayOutcome.capHits] (Issue
		 * #1645). Pinned, in the style of [SCHEMA_VERSION_INTRODUCING_PLANNED_STOPS].
		 */
		const val SCHEMA_VERSION_INTRODUCING_RETRY_CAPS: Int = 36

		/**
		 * Schema version that introduced the renewal figures of [RailwayOutcome] (Issue #1589). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_THROUGH_ROUTE_CAPACITY].
		 */
		const val SCHEMA_VERSION_INTRODUCING_ROUTE_RENEWALS: Int = 39

		/**
		 * Schema version that added the declared model profile's values to [modelProfile] (Issue #1587). Pinned, in the
		 * style of [SCHEMA_VERSION_INTRODUCING_EMERGENCY_CHANNEL].
		 */
		const val SCHEMA_VERSION_INTRODUCING_DECLARED_MODEL_PROFILE: Int = 26

		/**
		 * Schema version that introduced [RailwayOutcome.stationTrackUses], [RailwayOutcome.stationTrackDeviations] and
		 * the denial code `TRAIN_DWELLING` (Issue #1590). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_EMERGENCY_CHANNEL].
		 */
		const val SCHEMA_VERSION_INTRODUCING_PLANNED_STOPS: Int = 25

		/**
		 * Schema version that introduced [emergencyLatencyBreaches], `TIMEOUT_WITH_EMERGENCY` and the emergency
		 * fields of the command stream (Issue #1484). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_TRANSLATION_REFUSALS].
		 */
		const val SCHEMA_VERSION_INTRODUCING_EMERGENCY_CHANNEL: Int = 24

		/**
		 * Schema version that introduced [translationRefusalsByCode] and [translationRefusalsByAuthor] (Issue #1572).
		 * Pinned, in the style of [SCHEMA_VERSION_INTRODUCING_COMMAND_STREAM].
		 */
		const val SCHEMA_VERSION_INTRODUCING_TRANSLATION_REFUSALS: Int = 23

		/**
		 * Schema version that introduced the command stream and its figures (Issue #1482). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_STALE_REFUSALS_BY_AUTHOR].
		 */
		const val SCHEMA_VERSION_INTRODUCING_COMMAND_STREAM: Int = 22

		/**
		 * Schema version that introduced [staleRefusalsByAuthor] (Issue #1481). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_WATCHDOG_END_CAUSES].
		 */
		const val SCHEMA_VERSION_INTRODUCING_STALE_REFUSALS_BY_AUTHOR: Int = 21

		/**
		 * Schema version that introduced the typed denial keys and deleted `CONDITION_FAILED` (Issue #1464). A file
		 * of an older schema has no typed denial figures and may carry the deleted name. Pinned so a later bump does
		 * not move it.
		 */
		const val SCHEMA_VERSION_INTRODUCING_TYPED_DENIALS: Int = 19

		/**
		 * Schema version that introduced the run watchdog's end causes [RunEndCause.ENGINE_STALLED] and
		 * [RunEndCause.DISPATCHER_IDLE] (Issue #1485). Pinned, in the style of
		 * [SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE]; the tests that pin the current version compare against it.
		 */
		const val SCHEMA_VERSION_INTRODUCING_WATCHDOG_END_CAUSES: Int = 20

		/**
		 * Schema version that introduced the clean-run rule's counters (Issue #1476). A file of an older
		 * schema is never clean ([CleanRunRule]). Pinned, like
		 * [SCHEMA_VERSION_INTRODUCING_ACTIONABLE_TICK_RATE], so a later bump does not re-flag it.
		 */
		const val SCHEMA_VERSION_INTRODUCING_CLEAN_RUN_RULE: Int = 17

		/**
		 * Schema version that introduced [actionableTickRate] (Issue #927). Snapshots decoded
		 * from older files (schema < this) predate [TickOutcome.LLM_SILENT_NONACTIONABLE], so
		 * their [actionableTickRate] is defaulted to [llmSuccessRate] rather than genuinely
		 * measured — see [DefaultDispatcherRunRecorder]'s comparability note. Pinned to `6`
		 * (not [CURRENT_SCHEMA_VERSION]) so a future unrelated schema bump does not re-flag
		 * version-6 files, which DO carry a genuine [actionableTickRate].
		 */
		const val SCHEMA_VERSION_INTRODUCING_ACTIONABLE_TICK_RATE: Int = 6
	}

	init {
		val outcomeSum = ticksByOutcome.values.sum()
		require(outcomeSum == totalTicks) {
			"ticksByOutcome.values.sum()=$outcomeSum must equal totalTicks=$totalTicks"
		}
	}
}

// ── Typed convenience views ───────────────────────────────────────────────────

/** Returns [DispatcherRunSnapshot.ticksByOutcome] with enum keys restored. */
fun DispatcherRunSnapshot.ticksByOutcomeTyped(): Map<TickOutcome, Long> =
	ticksByOutcome.mapKeys { (k, _) -> TickOutcome.valueOf(k) }

/** Returns [DispatcherRunSnapshot.timeoutNoOpByCause] with enum keys restored. */
fun DispatcherRunSnapshot.timeoutNoOpByCauseTyped(): Map<TimeoutNoOpCause, Long> =
	timeoutNoOpByCause.mapKeys { (k, _) -> TimeoutNoOpCause.valueOf(k) }

/**
 * Returns [DispatcherRunSnapshot.rejectionsByCode] with enum keys restored. A name that is no longer a
 * [RejectionCode] (a file of an older schema) is skipped and logged at DEBUG (Issue #1464, #1463 KTL 2).
 */
fun DispatcherRunSnapshot.rejectionsByCodeTyped(): Map<RejectionCode, Long> =
	typedSkippingLegacyNames(rejectionsByCode, "rejectionsByCode") { name ->
		RejectionCode.entries.firstOrNull { it.name == name }
	}

/**
 * Returns [DispatcherRunSnapshot.applyFailuresByCode] with enum keys restored. A name that is no longer an
 * [ApplyFailureCode] — `CONDITION_FAILED`, which every file before schema 19 carries — is skipped and logged at
 * DEBUG (Issue #1464, #1463 KTL 2).
 */
fun DispatcherRunSnapshot.applyFailuresByCodeTyped(): Map<ApplyFailureCode, Long> =
	typedSkippingLegacyNames(applyFailuresByCode, "applyFailuresByCode") { name ->
		ApplyFailureCode.entries.firstOrNull { it.name == name }
	}

private val snapshotLogger = KotlinLogging.logger {}

private fun <E : Enum<E>> DispatcherRunSnapshot.typedSkippingLegacyNames(
	counts: Map<String, Long>,
	field: String,
	lookup: (String) -> E?
): Map<E, Long> =
	buildMap {
		counts.forEach { (name, count) ->
			val code = lookup(name)
			if (code == null) {
				snapshotLogger.debug {
					"Run $runId (schema $schemaVersion): skipping the legacy $field name '$name' ($count)"
				}
			} else {
				put(code, count)
			}
		}
	}

/** Returns [DispatcherRunSnapshot.actionsByAuthor] with enum keys restored. */
fun DispatcherRunSnapshot.actionsByAuthorTyped(): Map<ActionAuthor, Long> =
	actionsByAuthor.mapKeys { (k, _) -> ActionAuthor.valueOf(k) }
