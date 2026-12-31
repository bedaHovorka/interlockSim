/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.persistence

import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsSnapshot
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import cz.vutbr.fit.interlockSim.util.createDirectories
import cz.vutbr.fit.interlockSim.util.deleteFile
import cz.vutbr.fit.interlockSim.util.renameFile
import cz.vutbr.fit.interlockSim.util.writeTextFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * One finished run without an LLM dispatcher, as [RunRecordJsonWriter] needs it (Issue #1327).
 *
 * @property record The run record of the run (`RunRecordSource.runRecord`).
 * @property runId The run's id; the file name ends with it, as on the JVM.
 * @property example The example the run ran, persisted as the snapshot's `example`; `null` when unknown.
 * @property requestedEndTime The horizon the run was started with; `null` or not positive when none.
 * @property processFailure The process failure that ended the run (`ProcessFailedException.processFailure`,
 *   Issue #1112); `null` when no process failed.
 * @property engineRetryBound Whether the kernel's integration retry bound ended the run
 *   (`EngineRetryBoundException`, Issue #1112).
 * @property watchdogStop The run watchdog's cause when it ended the run (`WatchdogStopException.stopCause`,
 *   Issue #1485); `null` when it did not.
 * @property traffic The traffic the run ran (Issue #1641): its four keys `trafficSeed`, `timetableRevision`,
 *   `timetableLevel` and `disturbanceRange`; `null` when the run ran no known traffic, which writes all four as null.
 * @property capturedFatalSimExceptionCount The FATAL `SimulationException` log events the run counted from inside
 *   the run (Issue #1625; the JVM `sim` mode's `RunFatalCapture`); `null` when not measured -- always on the native
 *   `fast-sim`, which has no Logback -- and never `0` for that.
 * @property capturedFatalSimExceptionFirstMessage The first text the capture matched; `null` when its count is
 *   `null` or `0`.
 * @property endedEarly Whether the host knows the run stopped before its main loop reached its end time, for a
 *   cause none of the specific fields above names (an `errorStop`, a drained event queue). It stands in for the
 *   horizon of a run started without one (the JVM `sim` mode, Issue #1625): the run is then `TERMINATED_EARLY`.
 * @property javaRuntimeVersion The `java.runtime.version` of the JVM that ran the run (Issue #1823); `null` on the
 *   native `fast-sim`, which has no JVM.
 */
data class RecordedRun(
	val record: RunRecord,
	val runId: String,
	val example: String?,
	val requestedEndTime: Double?,
	val processFailure: ProcessFailure? = null,
	val engineRetryBound: Boolean = false,
	val watchdogStop: WatchdogStopCause? = null,
	val traffic: TrafficIdentity? = null,
	val capturedFatalSimExceptionCount: Long? = null,
	val capturedFatalSimExceptionFirstMessage: String? = null,
	val endedEarly: Boolean = false,
	val javaRuntimeVersion: String? = null
)

/**
 * A run the engine-liveness trigger of the run watchdog cancelled and that did not return within the grace period
 * (Issue #1485): it has no [RunRecord], because its run end was never delivered.
 * [RunRecordJsonWriter.writeEngineStalled] writes its minimal run JSON from what is safe to read while its
 * simulation thread still spins.
 *
 * @property runId The run's id; the file name ends with it.
 * @property example The example the run ran; `null` when unknown.
 * @property simTime The simulated time at which simulated time stopped.
 * @property latest The latest metrics snapshot (`MetricsCollectionService.latestSnapshot`, safe from any thread).
 * @property capacityShownToDispatcher The capacity a dispatcher wiring recorded before the run; it decides the arm
 *   as [RunRecordJsonWriter.arm] does. `null` when no dispatcher was wired.
 * @property traffic The traffic the run ran (Issue #1641), as [RecordedRun.traffic].
 * @property capturedFatalSimExceptionCount The in-run FATAL count at the stall, as
 *   [RecordedRun.capturedFatalSimExceptionCount]: the JVM `sim` mode's stall sink passes its capture (Issue #1625
 *   review); `null` (not measured) on native.
 * @property capturedFatalSimExceptionFirstMessage The first text the capture matched, as
 *   [RecordedRun.capturedFatalSimExceptionFirstMessage].
 * @property javaRuntimeVersion The JVM that ran the run, as [RecordedRun.javaRuntimeVersion].
 */
data class StalledRun(
	val runId: String,
	val example: String?,
	val simTime: Double,
	val latest: MetricsSnapshot,
	val capacityShownToDispatcher: Int?,
	val traffic: TrafficIdentity? = null,
	val capturedFatalSimExceptionCount: Long? = null,
	val capturedFatalSimExceptionFirstMessage: String? = null,
	val javaRuntimeVersion: String? = null
)

/**
 * Writes the run JSON of a run without an LLM dispatcher from its [RunRecord], on every platform
 * (Issue #1327, Goal 6: "every harness prints and persists the same run record").
 *
 * ## Why it is here
 *
 * The JVM writes the run JSON through `DispatcherRunSummaries.finishAndPersist` and
 * `DefaultRunSnapshotStore`, whose `@Serializable` snapshot types live in `:dispatcher-agent`, a JVM
 * module the native `fast-sim` binary must never depend on. Moving those types would pull LLM types into
 * `:core`, and a writer inside `:fast-sim` could not be tested on the JVM. So this writer builds the same
 * JSON with [buildJsonObject] from what a run without a dispatcher agent has: its run record. No
 * serialization type is part of its public signature: it returns a `String` or writes to a path.
 *
 * ## The snapshot keys are a copy (schema-change checklist)
 *
 * The key names below repeat the properties of `DispatcherRunSnapshot`, `RunParameters` and
 * `RailwayOutcome` as strings, and [SCHEMA_VERSION] repeats `DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION`.
 * A schema change therefore has to change this writer too; `RunRecordJsonReadBackTest` in `:desktop-ui`
 * reads its output with `DefaultRunSnapshotStore.readAll` and fails when it no longer equals the JVM file.
 *
 * ## What it decides, as the JVM path does
 *
 * - **Arm** ([arm]): `RULE_BASED` when the run recorded a capacity shown to a dispatcher (every
 *   dispatcher wiring records one; `wireSynchronousDispatcher` is the only one on the native target),
 *   otherwise `NO_DISPATCHER` — the rule of `DispatcherRunSummaries.withDispatcherArm`.
 * - **End cause** ([endCause]): `PROCESS_FAILED` when a simulation process died (Issue #1112, the main
 *   process included), `ENGINE_RETRY_BOUND` when the kernel's integration retry bound ended the run,
 *   `ENGINE_STALLED` or `DISPATCHER_IDLE` when the run watchdog did (Issue #1485);
 *   otherwise `TERMINATED_EARLY` when the kernel clock stopped short of the horizon by more than
 *   max(1 s, 5 %) (`RunCompletionCheck`); otherwise `STARVED` when no train left the railway
 *   (`starvationAdjusted`), else `NATURAL_COMPLETION`. The snapshot's `processFailure` carries the failure.
 * - **Parameters**: the values a JVM run records with no `-Dinterlocksim.dispatcher.*` property
 *   (`ruleBasedRunParameters` over `DispatcherRunConfig.fromProperties` and the shipped
 *   `dispatcher-defaults.properties`), so the report puts a native run into the same cell as a JVM one.
 * - **Dispatcher figures**: a run without a dispatcher agent has no ticks and no dispatcher actions. The
 *   count maps are written empty, which every reader treats as zero; the JVM writes the same counts as
 *   zero-valued keys. The exceptions are the keys of the clean-run rule (Issue #1476), which carry every key
 *   as the JVM does: `actionsByAuthor` holds the kernel's expiry acts under `EXPIRY`, `countedAutomatics`
 *   holds them by row, `silentCyclesByCause` is all zero, and `commandSource` is `RULE_BASED` or `NONE`
 *   with an empty name, by the arm. A run the watchdog ended adds its one act (Issue #1485): `WATCHDOG_STOP`
 *   is `1` and so is the `WATCHDOG` author, as `DefaultDispatcherRunRecorder.finish` writes them.
 *
 * The file goes to `<runsRoot>/<arm in lower case>/<timestamp>-<run id>.json`, the layout of
 * `DefaultRunSnapshotStore.write`, written to `<name>.json.tmp` first and renamed into place.
 *
 * @since Issue #1327 (Goal 6)
 */
object RunRecordJsonWriter {
	/**
	 * The keys of the command stream (Issue #1482, schema 22; `emergencyLatencyBreaches` schema 24, Issue #1484), absent in a run without the routing thread; the JVM
	 * `DispatcherRunSnapshot` spells them alike.
	 */
	val COMMAND_STREAM_KEYS: List<String> =
		listOf(
			"drainLagDnDistribution",
			"drainLagDoDistribution",
			"cyclesPartial",
			"cyclesRefused",
			"cyclesStale",
			"cyclesUndrained",
			"cyclesTimedOut",
			"emergencyLatencyBreaches",
			"commandStream"
		)

	/**
	 * The keys of the in-run FATAL capture (Issue #1625, schema 50): written from [RecordedRun] and [StalledRun],
	 * `null` when not measured (every native run).
	 */
	val FATAL_CAPTURE_KEYS: List<String> =
		listOf("capturedFatalSimExceptionCount", "capturedFatalSimExceptionFirstMessage")

	/** The run JSON schema this writer produces; equal to `DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION`. */
	const val SCHEMA_VERSION: Int = 56

	/**
	 * The oldest run JSON schema whose recordings a replay under [SCHEMA_VERSION] accepts (`ReplayHeader`, Issues
	 * #1616, #1714): every bump since only added figures the replay comparison takes as not recorded (53: the R40
	 * count) or does not compare (54: the counters of cycles that failed after an emission; 55: the operator row counts;
	 * 56: the Java runtime version). Next to [SCHEMA_VERSION] so a join renumbers both;
	 * a later bump that changes what a recording means sets it to [SCHEMA_VERSION].
	 */
	const val REPLAYABLE_OLDER_SCHEMA_VERSION: Int = 52

	/**
	 * The timetable keys of the traffic identity (Issue #1641, schema 37), null for a run without a
	 * timetable; `trafficSeed` is the fourth key of the identity. The JVM `DispatcherRunSnapshot` spells them alike.
	 */
	val TIMETABLE_KEYS: List<String> = listOf("timetableRevision", "timetableLevel", "disturbanceRange")

	/**
	 * The keys of the dispatcher queue depths (Issue #1624, schema 51): `null` for a run without the
	 * routing thread, so `null` in every file this writer produces. In a routed run `queueDepthLowDistribution` is what
	 * each drain took (replay-comparable); `queueDepthHighDistribution` and `queueOldestAgeMax` depend on the routing
	 * thread's wall-clock timing and are not.
	 */
	val QUEUE_DEPTH_KEYS: List<String> =
		listOf("queueDepthHighDistribution", "queueDepthLowDistribution", "queueOldestAgeMax")

	/** `commandSource.kind` of a run that wired the synchronous rule-based dispatcher (Issue #1476). */
	const val SOURCE_RULE_BASED: String = "RULE_BASED"

	/** `commandSource.kind` of a run that wired no dispatcher (Issue #1476). */
	const val SOURCE_NONE: String = "NONE"

	/**
	 * The `ActionAuthor` names, as `actionsByAuthor` spells them; every one is written, so a reader sees the
	 * same keys as in a JVM file. `RunRecordJsonReadBackTest` holds this list to the enum.
	 */
	val AUTHOR_KEYS: List<String> =
		listOf(
			"LLM",
			"TIMEOUT_NOOP",
			"RULE_BASED",
			"RULE_FALLBACK",
			"SAFETY_NET",
			"OPERATOR",
			"EXPIRY",
			"ORPHAN_SWEEP",
			"EMERGENCY_SYSTEM",
			"WATCHDOG"
		)

	/** The `CountedAutomatic` names, as `countedAutomatics` spells them; held to the enum like [AUTHOR_KEYS]. */
	val COUNTED_AUTOMATIC_KEYS: List<String> =
		listOf(
			"EXPIRY_WHOLE_HOLDING",
			"EXPIRY_OCCUPYING_TAIL",
			"EXPIRY_ON_REQUEST",
			"SWEEP_STALE",
			"SWEEP_PARTIAL",
			"SWEEP_PHANTOM",
			"EMERGENCY_RESTRICTION",
			"WATCHDOG_STOP"
		)

	/**
	 * The `SilentCycleCause` names a file of [SCHEMA_VERSION] carries, as `silentCyclesByCause` spells them; held to
	 * the enum like [AUTHOR_KEYS]. Schema 42 (Issue #1635) retired `EMPTY_PLAN` and added the four SP11 causes.
	 */
	val SILENT_CYCLE_CAUSE_KEYS: List<String> =
		listOf(
			"TIMEOUT",
			"THINKING_TRUNCATED",
			"NO_OP",
			"EXCEPTION",
			"BREAKER_OPEN",
			"NO_TOOL_CALL",
			"PARSE_ERROR",
			"TRANSPORT",
			"ITERATIONS_EXHAUSTED"
		)

	/**
	 * The `GEOMETRICALLY_IMPOSSIBLE/<reason>` reason of a geometric denial built without a [GeometricReason]
	 * (Issue #1464); the JVM recorder files such a denial under it.
	 */
	const val UNCLASSIFIED_DETAIL: String = "UNCLASSIFIED"

	/**
	 * The commit codes kept out of `commitRefusalsByCode` (#1463 Q6): a pacing outcome, counted in
	 * `staleRefusals`, and a release refusal, which is no refused command. The JVM recorder reads the same set.
	 */
	val NOT_COMMIT_REFUSALS: Set<DenialCode> = setOf(DenialCode.STALE_SNAPSHOT, DenialCode.RELEASE_REFUSED)

	/** The `denialsByCode` keys, in [DenialCode] order, as the JVM recorder writes them (Issue #1464). */
	val DENIAL_CODE_KEYS: List<String> get() = DenialCode.entries.map { it.name }

	/** The `denialsByClass` keys, in [DenialClass] order (Issue #1464). */
	val DENIAL_CLASS_KEYS: List<String> get() = DenialClass.entries.map { it.name }

	/**
	 * The `denialsByCodeAndDetail` keys: one per [GeometricReason] in its order, then [UNCLASSIFIED_DETAIL], each
	 * prefixed `GEOMETRICALLY_IMPOSSIBLE/` (Issue #1464).
	 */
	val GEOMETRIC_DETAIL_KEYS: List<String>
		get() = (GeometricReason.entries.map { it.name } + UNCLASSIFIED_DETAIL).map { geometricDetailKey(it) }

	/** The `commitRefusalsByCode` keys: the commit codes in [DenialCode] order without [NOT_COMMIT_REFUSALS]. */
	val COMMIT_REFUSAL_KEYS: List<String>
		get() =
			DenialCode.entries
				.filter { it.stage == DenialStage.COMMIT && it !in NOT_COMMIT_REFUSALS }
				.map { it.name }

	/** The `denialsByCodeAndDetail` key of a geometric denial with [reason]. */
	fun geometricDetailKey(reason: String): String = "${DenialCode.GEOMETRICALLY_IMPOSSIBLE.name}/$reason"

	private const val AUTHOR_EXPIRY: String = "EXPIRY"

	private const val AUTHOR_WATCHDOG: String = "WATCHDOG"

	private const val WATCHDOG_STOP_ROW: String = "WATCHDOG_STOP"

	/** The arm of a run that wired the synchronous rule-based dispatcher. */
	const val ARM_RULE_BASED: String = "RULE_BASED"

	/** The arm of a run that wired no dispatcher at all. */
	const val ARM_NO_DISPATCHER: String = "NO_DISPATCHER"

	/** The run reached its horizon and the railway made progress. */
	const val END_NATURAL_COMPLETION: String = "NATURAL_COMPLETION"

	/** The run stopped short of its horizon. */
	const val END_TERMINATED_EARLY: String = "TERMINATED_EARLY"

	/** The run reached its horizon, but no train left the railway. */
	const val END_STARVED: String = "STARVED"

	/** A simulation process failed, so the run ended at the failure (Issue #1112). */
	const val END_PROCESS_FAILED: String = "PROCESS_FAILED"

	/** The kernel's integration retry bound ended the run (Issue #1112, kDisco#85). */
	const val END_ENGINE_RETRY_BOUND: String = "ENGINE_RETRY_BOUND"

	/** The engine-liveness trigger of the run watchdog ended the run (Issue #1485). */
	const val END_ENGINE_STALLED: String = "ENGINE_STALLED"

	/** The idle-work trigger of the run watchdog ended the run (Issue #1485). */
	const val END_DISPATCHER_IDLE: String = "DISPATCHER_IDLE"

	/** The dispatcher failure bound ended the run (Issue #1585). */
	const val END_DISPATCHER_FAILURE_BOUND: String = "DISPATCHER_FAILURE_BOUND"

	/** Shortfall tolerated as complete, as a fraction of the horizon (`RunCompletionCheck`). */
	private const val TOLERANCE_FRACTION: Double = 0.05

	/** Smallest shortfall tolerated as complete, in seconds (`RunCompletionCheck`). */
	private const val MIN_TOLERANCE_SECONDS: Double = 1.0

	// The rule-based parameters of a JVM run with no -D property (ruleBasedRunParameters).
	private const val DEFAULT_TICK_PERIOD_MS: Long = 0L
	private const val DEFAULT_HISTORY_N: Int = 0
	private const val DEFAULT_MAX_ACTIONS_PER_TICK: Int = 3
	private const val DEFAULT_INFERENCE_TIMEOUT_SECONDS: Long = 30L
	private const val DEFAULT_CIRCUIT_BREAKER_FAILURE_THRESHOLD: Int = 3
	private const val DEFAULT_CIRCUIT_BREAKER_COOLDOWN_SECONDS: Double = 60.0

	/** Suffix of the temporary file [write] renames into place. */
	private const val TEMPORARY_SUFFIX: String = ".tmp"

	private val UNSAFE_RUN_ID_CHARACTERS = Regex("[^A-Za-z0-9._-]")

	private val prettyJson = Json { prettyPrint = true }

	/** The dispatcher arm the run JSON of [record] is filed under: [ARM_RULE_BASED] or [ARM_NO_DISPATCHER]. */
	fun arm(record: RunRecord): String = armOf(record.capacityShownToDispatcher)

	private fun armOf(capacityShownToDispatcher: Int?): String =
		capacityShownToDispatcher?.let { ARM_RULE_BASED } ?: ARM_NO_DISPATCHER

	/**
	 * The end cause of [run]: [END_PROCESS_FAILED], [END_ENGINE_RETRY_BOUND], [END_ENGINE_STALLED],
	 * [END_DISPATCHER_IDLE], [END_DISPATCHER_FAILURE_BOUND], [END_NATURAL_COMPLETION], [END_TERMINATED_EARLY] or
	 * [END_STARVED].
	 */
	fun endCause(run: RecordedRun): String =
		when {
			run.processFailure != null -> END_PROCESS_FAILED
			run.engineRetryBound -> END_ENGINE_RETRY_BOUND
			run.watchdogStop == WatchdogStopCause.ENGINE_STALLED -> END_ENGINE_STALLED
			run.watchdogStop == WatchdogStopCause.DISPATCHER_IDLE -> END_DISPATCHER_IDLE
			run.watchdogStop == WatchdogStopCause.DISPATCHER_FAILURE_BOUND -> END_DISPATCHER_FAILURE_BOUND
			run.endedEarly -> END_TERMINATED_EARLY
			!reachedHorizon(run.record.endTime, run.requestedEndTime) -> END_TERMINATED_EARLY
			run.record.trainsExited == 0 -> END_STARVED
			else -> END_NATURAL_COMPLETION
		}

	/**
	 * Whether a run that [reached] this simulated time counts as complete for the [requested] end time: short of it by
	 * at most 5 % or 1 s, whichever is more. The native exit code uses it too (Issue #1968). `true` without a horizon.
	 */
	fun reachedHorizon(
		reached: Double,
		requested: Double?
	): Boolean {
		if (requested == null || requested <= 0.0) return true
		val tolerance = maxOf(MIN_TOLERANCE_SECONDS, requested * TOLERANCE_FRACTION)
		return reached >= requested - tolerance
	}

	/** The run JSON of [run], in the format `DefaultRunSnapshotStore.readAll` reads. */
	fun snapshotJson(run: RecordedRun): String = prettyJson.encodeToString(JsonObject.serializer(), snapshot(run))

	/** The file name of a run JSON: [timestamp], then [runId] with every unsafe character replaced by `_`. */
	fun fileName(
		timestamp: String,
		runId: String
	): String = "$timestamp-${runId.replace(UNSAFE_RUN_ID_CHARACTERS, "_")}.json"

	/**
	 * Writes the run JSON of [run] under its arm directory below [runsRoot], creating the directories.
	 *
	 * @param timestamp The local start of the file name, `yyyyMMdd-HHmmss` as on the JVM.
	 * @return the path written.
	 * @throws IllegalStateException if a directory or the file cannot be written.
	 */
	fun write(
		runsRoot: String,
		run: RecordedRun,
		timestamp: String
	): String = writeJson(runsRoot, arm(run.record), run.runId, snapshotJson(run), timestamp)

	/**
	 * Writes the minimal run JSON of [run] (Issue #1485, owner ruling), the one the JVM writes through
	 * `DispatcherRunSummaries.persistEngineStall`: the end cause [END_ENGINE_STALLED]; the run identity; the
	 * railway figures of the latest metrics snapshot, with [StalledRun.simTime] as the end time (end time not
	 * reached); the watchdog's one act (`WATCHDOG_STOP` and the `WATCHDOG` author at 1). Every other counter is
	 * zero and every other figure absent. Same layout and atomic rename as [write].
	 *
	 * @return the path written.
	 * @throws IllegalStateException if a directory or the file cannot be written.
	 */
	fun writeEngineStalled(
		runsRoot: String,
		run: StalledRun,
		timestamp: String
	): String = writeJson(runsRoot, armOf(run.capacityShownToDispatcher), run.runId, engineStalledJson(run), timestamp)

	/** The minimal run JSON of [run], in the format `DefaultRunSnapshotStore.readAll` reads (Issue #1485). */
	fun engineStalledJson(run: StalledRun): String =
		prettyJson.encodeToString(JsonObject.serializer(), engineStalledSnapshot(run))

	private fun writeJson(
		runsRoot: String,
		arm: String,
		runId: String,
		json: String,
		timestamp: String
	): String {
		val armDirectory = "${runsRoot.trimEnd('/')}/${arm.lowercase()}"
		createDirectories(armDirectory)
		val path = "$armDirectory/${fileName(timestamp, runId)}"
		// Through a temporary file with a fresh per-write name and one rename, as DefaultRunSnapshotStore
		// does with Files.createTempFile: a reader never sees a half-written JSON, and two writers of the
		// same final name -- the same second and run id -- never share their temporary file, so one
		// writer's rename cannot publish the other's in-flight bytes (Issue #1327 round of 2026-11-23).
		// readAll reads only names ending in .json, so it skips the temporary one either way.
		val temporary = temporaryPath(path)
		try {
			writeTextFile(temporary, json)
			renameFile(temporary, path)
		} catch (e: IllegalStateException) {
			deleteFile(temporary)
			throw e
		}
		return path
	}

	/**
	 * The temporary file [write] renames into place: [path] with a fresh random UUID before `.tmp`
	 * (`Uuid.random`, the same source as [newRunId]). One per write -- the name of
	 * `DefaultRunSnapshotStore.write`'s per-call temporary file is unique the same way -- so two
	 * writers of the same final name cannot race on one temporary file: the POSIX interleaving would
	 * let the first rename publish the second writer's in-flight bytes and fail the second rename.
	 * `internal` for the pin of that guarantee.
	 */
	@OptIn(ExperimentalUuidApi::class)
	internal fun temporaryPath(path: String): String = "$path.${Uuid.random()}$TEMPORARY_SUFFIX"

	/** A new random run id, a UUID like the JVM default (`UUID.randomUUID()`). */
	@OptIn(ExperimentalUuidApi::class)
	fun newRunId(): String = Uuid.random().toString()

	private fun snapshot(run: RecordedRun): JsonObject {
		val endCause = endCause(run)
		return buildJsonObject {
			put("schemaVersion", SCHEMA_VERSION)
			put("runId", run.runId)
			put("arm", arm(run.record))
			put("params", ruleBasedParameters())
			putDispatcherFigures(run.record, watchdogActs(run))
			put("completedNaturally", endCause == END_NATURAL_COMPLETION)
			put("endCause", endCause)
			put("railwayOutcome", railwayOutcome(run.record))
			putAbsent("loggedFatalSimExceptionCount", "loggedFatalSimExceptionFirstMessage")
			putAbsent("circuitBreakerState", "circuitBreakerTotalSkips", "circuitBreakerOpenCount")
			put("staleOriginRefusalsAfterSilentCycle", 0L)
			putAbsent(
				"skippedNextSectionOffers",
				"offeredNextSectionHops",
				"skippedNextSectionOffersStandingAtSignal",
				"longestSkippedOfferStreakCycles",
				"longestSkippedOfferStreakSimSeconds"
			)
			put("example", run.example)
			putAbsent("processWallSeconds")
			// Schema 15 (Issue #1342): a run without an LLM has no model profile.
			putAbsent("modelProfile")
			// Schema 16 (Issue #1342): a run without an LLM made no LLM calls — a measured zero, the
			// same figure a JVM recorder publishes for the run (RunRecordJsonReadBackTest compares
			// the whole snapshots).
			put("generationCutCycles", 0L)
			// Schema 42 (Issue #1635): a run without an LLM has no Ollama replies to describe.
			putAbsent("ollamaReplyStats")
			// Schema 45 (Issue #1588): a run without an LLM was given no tool surface.
			putAbsent("toolSurface", "toolNames")
			// Schema 46 (Issue #1639): a run without an LLM has no LLM cycles to count renewals in.
			putAbsent("maxLlmRenewalsInOneCycle", "actionLimitCyclesWithRenewal")
			// Schema 47 (Issue #1637): a run without an LLM sent no prompt to cut.
			putAbsent("promptPartCuts")
			putJsonObject("commandSource") {
				put("kind", if (arm(run.record) == ARM_RULE_BASED) SOURCE_RULE_BASED else SOURCE_NONE)
				put("name", "")
			}
			put("countedAutomatics", countedAutomatics(run.record, watchdogActs(run)))
			putJsonObject("silentCyclesByCause") { SILENT_CYCLE_CAUSE_KEYS.forEach { put(it, 0L) } }
			// Schema 18 (Issue #1112): the process failure that ended the run, `null` when none did.
			// Schema 20 (Issue #1485): the end causes ENGINE_STALLED and DISPATCHER_IDLE; a watchdog stop is the
			// WATCHDOG author's one act under the WATCHDOG_STOP row (countedAutomatics and actionsByAuthor above).
			put("processFailure", processFailure(run.processFailure))
			putTraffic(run.traffic)
			// Schema 44 (Issue #1586): a run without a dispatcher thread has no join to time out.
			putAbsent("dispatcherJoinTimeoutSeconds")
			// Schema 49 (Issue #1618): a run without an LLM dispatcher is never paced.
			putAbsent("pacingRateDistribution", "secondsAtMinimumSpeed")
			// Schema 50 (Issue #1625): the in-run FATAL capture, null when not measured.
			put("capturedFatalSimExceptionCount", run.capturedFatalSimExceptionCount)
			put("capturedFatalSimExceptionFirstMessage", run.capturedFatalSimExceptionFirstMessage)
			// Schema 51 (Issue #1624): a run without the routing thread has no queue depths.
			putAbsent(*QUEUE_DEPTH_KEYS.toTypedArray())
			// Schema 54 (Issue #1714): a run without an LLM has no LLM cycle that failed after an emission.
			putAbsent("cyclesFailedAfterEmissionByCause")
			// Schema 56 (Issue #1823): the JVM that ran the run, null on native.
			put("javaRuntimeVersion", run.javaRuntimeVersion)
		}
	}

	/**
	 * The traffic identity of a run (Issue #1641, schema 37): `trafficSeed` and [TIMETABLE_KEYS], each
	 * `null` when the run did not record it.
	 */
	private fun JsonObjectBuilder.putTraffic(traffic: TrafficIdentity?) {
		put("trafficSeed", traffic?.trafficSeed)
		put("timetableRevision", traffic?.timetableRevision)
		put("timetableLevel", traffic?.timetableLevel?.name)
		put("disturbanceRange", traffic?.disturbanceRange?.name)
	}

	/**
	 * The minimal snapshot of [run] (Issue #1485), key for key what `engineStalledSnapshot` of `:dispatcher-agent`
	 * builds for the same run: the zero and absent figures of a run that recorded nothing (`abortedSnapshot`).
	 */
	private fun engineStalledSnapshot(run: StalledRun): JsonObject {
		val arm = armOf(run.capacityShownToDispatcher)
		return buildJsonObject {
			put("schemaVersion", SCHEMA_VERSION)
			put("runId", run.runId)
			put("arm", arm)
			put("params", ruleBasedParameters())
			put("totalTicks", 0L)
			putJsonObject("ticksByOutcome") {}
			putJsonObject("timeoutNoOpByCause") {}
			put("llmSuccessRate", 0.0)
			put("actionableTickRate", 0.0)
			put("noOpRate", 0.0)
			put("invalidOutputRate", 0.0)
			put("repairSuccessRate", 0.0)
			putJsonObject("emittedByActionType") {}
			putJsonObject("rejectionsByCode") {}
			putJsonObject("applyFailuresByCode") {}
			put("validAt1", 0.0)
			putAbsent("correctAt1", "oracleAgreementAt1", "latencyP50Ms", "latencyP95Ms", "latencyMaxMs")
			putJsonObject("actionsByAuthor") { AUTHOR_KEYS.forEach { put(it, if (it == AUTHOR_WATCHDOG) 1L else 0L) } }
			put("unattributedApplies", 0L)
			put("terminalFallbackEngaged", false)
			putAbsent("terminalFallbackTickIndex")
			put("c7Clean", true)
			put("completedNaturally", false)
			put("endCause", END_ENGINE_STALLED)
			putJsonObject("railwayOutcome") {
				put("journeysCompleted", run.latest.completedTrains.toLong())
				put("conflicts", run.latest.conflictCount.toLong())
				put("unresolvedAtRunEnd", run.latest.unresolvedAtRunEndCount.toLong())
				put("endTime", run.simTime)
				put("endTimeReached", false)
				put("simulationSeconds", run.simTime)
			}
			putAbsent("loggedFatalSimExceptionCount", "loggedFatalSimExceptionFirstMessage")
			putAbsent("circuitBreakerState", "circuitBreakerTotalSkips", "circuitBreakerOpenCount")
			putAbsent("staleOriginRefusalsAfterSilentCycle")
			putAbsent(
				"skippedNextSectionOffers",
				"offeredNextSectionHops",
				"skippedNextSectionOffersStandingAtSignal",
				"longestSkippedOfferStreakCycles",
				"longestSkippedOfferStreakSimSeconds"
			)
			put("example", run.example)
			putAbsent("processWallSeconds", "modelProfile", "generationCutCycles", "ollamaReplyStats")
			putAbsent("toolSurface", "toolNames")
			putAbsent("maxLlmRenewalsInOneCycle", "actionLimitCyclesWithRenewal", "promptPartCuts")
			putJsonObject("commandSource") {
				put("kind", if (arm == ARM_RULE_BASED) SOURCE_RULE_BASED else SOURCE_NONE)
				put("name", "")
			}
			putJsonObject("countedAutomatics") { put(WATCHDOG_STOP_ROW, 1L) }
			putAbsent("silentCyclesByCause", "processFailure")
			putTraffic(run.traffic)
			putAbsent("dispatcherJoinTimeoutSeconds", "pacingRateDistribution", "secondsAtMinimumSpeed")
			put("capturedFatalSimExceptionCount", run.capturedFatalSimExceptionCount)
			put("capturedFatalSimExceptionFirstMessage", run.capturedFatalSimExceptionFirstMessage)
			putAbsent(*QUEUE_DEPTH_KEYS.toTypedArray())
			putAbsent("cyclesFailedAfterEmissionByCause")
			put("javaRuntimeVersion", run.javaRuntimeVersion)
		}
	}

	/** The `processFailure` object of [failure], as `DispatcherRunSnapshot.processFailure` serializes it. */
	private fun processFailure(failure: ProcessFailure?): JsonElement {
		if (failure == null) return JsonNull
		return buildJsonObject {
			put("processName", failure.processName)
			put("exceptionType", failure.exceptionType)
			put("message", failure.message)
			put("time", failure.time)
		}
	}

	/**
	 * The counted automatics of [record] by row (Issue #1476): the kernel's expiry acts. A run without a
	 * dispatcher agent wires no orphan sweeper and no emergency path, so those rows are `0`; the watchdog row
	 * holds [watchdogActs] (Issue #1485).
	 */
	private fun countedAutomatics(
		record: RunRecord,
		watchdogActs: Long
	): JsonObject {
		val counts =
			mapOf(
				"EXPIRY_WHOLE_HOLDING" to record.wholeHoldingExpiryActs.toLong(),
				"EXPIRY_OCCUPYING_TAIL" to record.tailExpiryActs.toLong(),
				"EXPIRY_ON_REQUEST" to record.requestExpiryActs.toLong(),
				WATCHDOG_STOP_ROW to watchdogActs
			)
		return buildJsonObject { COUNTED_AUTOMATIC_KEYS.forEach { put(it, counts[it] ?: 0L) } }
	}

	/**
	 * The watchdog's acts in [run] (Issue #1485): `1` when the watchdog's end cause won, else `0`. A process
	 * failure or the engine retry bound outranks a stop in [endCause], and then the watchdog did not end the run.
	 * The dispatcher failure bound (Issue #1585) is a watchdog end cause too.
	 */
	private fun watchdogActs(run: RecordedRun): Long = if (endCause(run) in WATCHDOG_END_CAUSES) 1L else 0L

	/** The end causes of the run watchdog (Issue #1485) and of the dispatcher failure bound (Issue #1585). */
	private val WATCHDOG_END_CAUSES = setOf(END_ENGINE_STALLED, END_DISPATCHER_IDLE, END_DISPATCHER_FAILURE_BOUND)

	/** The expiry acts of [record], the `EXPIRY` author's actions (Issue #1476). */
	private fun expiryActs(record: RunRecord): Long =
		(record.wholeHoldingExpiryActs + record.tailExpiryActs + record.requestExpiryActs).toLong()

	/** What a dispatcher recorder holds after a run in which no dispatcher agent ticked. */
	private fun JsonObjectBuilder.putDispatcherFigures(
		record: RunRecord,
		watchdogActs: Long
	) {
		put("totalTicks", 0L)
		putJsonObject("ticksByOutcome") {}
		putJsonObject("timeoutNoOpByCause") {}
		put("llmSuccessRate", 0.0)
		put("actionableTickRate", 0.0)
		put("noOpRate", 0.0)
		put("invalidOutputRate", 0.0)
		put("repairSuccessRate", 0.0)
		putJsonObject("emittedByActionType") {}
		putJsonObject("rejectionsByCode") {}
		putJsonObject("applyFailuresByCode") {}
		put("validAt1", 0.0)
		putAbsent("correctAt1", "oracleAgreementAt1", "latencyP50Ms", "latencyP95Ms", "latencyMaxMs")
		putJsonObject("actionsByAuthor") {
			AUTHOR_KEYS.forEach {
				val acts =
					when (it) {
						AUTHOR_EXPIRY -> expiryActs(record)
						AUTHOR_WATCHDOG -> watchdogActs
						else -> 0L
					}
				put(it, acts)
			}
		}
		put("unattributedApplies", 0L)
		put("terminalFallbackEngaged", false)
		putAbsent("terminalFallbackTickIndex")
		put("c7Clean", true)
		// Schema 19 (Issue #1464): a run without a dispatcher agent recorded no denial. Every count key is
		// written as zero, in the JVM recorder's key order, and the event array is empty.
		putZeros("denialsByCode", DENIAL_CODE_KEYS)
		putZeros("denialsByClass", DENIAL_CLASS_KEYS)
		putZeros("denialsByCodeAndDetail", GEOMETRIC_DETAIL_KEYS)
		putZeros("commitRefusalsByCode", COMMIT_REFUSAL_KEYS)
		put("staleRefusals", 0L)
		// Schema 21 (Issue #1481): the stale refusals by author, every author key, zero without a dispatcher agent.
		putZeros("staleRefusalsByAuthor", AUTHOR_KEYS)
		// Schema 23 (Issue #1572): the refusals at translation (a subset view of denialsByCode), by code and by
		// author, every key, zero without a dispatcher agent.
		putZeros("translationRefusalsByCode", DENIAL_CODE_KEYS)
		putZeros("translationRefusalsByAuthor", AUTHOR_KEYS)
		// Schema 52 (Issue #1619): the SEMI_AUTO rows the operator rejected; none without a dispatcher agent.
		put("operatorRejected", 0L)
		// Schema 55 (Issue #1729, F6): the SEMI_AUTO rows by approval, apart from the OPERATOR author totals; none
		// without a dispatcher agent.
		put("operatorApproved", 0L)
		put("operatorExpired", 0L)
		put("operatorApprovedStale", 0L)
		put("operatorExpiredStale", 0L)
		putJsonArray("denials") {}
		// Schema 22 (Issue #1482): a run without the routing thread records no command stream, so its D - N and D - O
		// distributions, cycle counters and stream are absent, as the JVM recorder writes them.
		putAbsent(*COMMAND_STREAM_KEYS.toTypedArray())
	}

	private fun ruleBasedParameters(): JsonObject =
		buildJsonObject {
			put("tickPeriodMs", DEFAULT_TICK_PERIOD_MS)
			put("historyN", DEFAULT_HISTORY_N)
			put("temperature", 0.0)
			put("maxActionsPerTick", DEFAULT_MAX_ACTIONS_PER_TICK)
			put("model", "")
			put("seed", JsonNull)
			put("inferenceTimeoutSeconds", DEFAULT_INFERENCE_TIMEOUT_SECONDS)
			put("promptVariant", "")
			put("circuitBreakerFailureThreshold", DEFAULT_CIRCUIT_BREAKER_FAILURE_THRESHOLD)
			put("circuitBreakerCooldownSeconds", DEFAULT_CIRCUIT_BREAKER_COOLDOWN_SECONDS)
		}

	/** The `RailwayOutcome` of [record], as `RunRecord.toRailwayOutcome` maps it on the JVM. */
	private fun railwayOutcome(record: RunRecord): JsonObject =
		buildJsonObject {
			put("journeysCompleted", record.journeysCompleted.toLong())
			put("trainsEntered", record.trainsEntered.toLong())
			put("trainsExited", record.trainsExited.toLong())
			put("maxConcurrentTrains", record.maxConcurrentTrains.toLong())
			put("blockTransitions", record.blockTransitions.toLong())
			put("conflicts", record.conflicts.toLong())
			put("failedReservations", record.failedReservations.toLong())
			put("unresolvedAtRunEnd", record.unresolvedAtRunEnd.toLong())
			put("wrongExits", record.wrongExits.toLong())
			put("unfinishedJourneys", record.unfinishedJourneys.toLong())
			put("failedReservationsByKind", countsByName(record.failedReservationsByKind))
			put("entryFailures", record.entryFailures.toLong())
			put("entryFailuresByKind", countsByName(record.entryFailuresByKind))
			put("stall", stall(record))
			put("expiredHoldingCount", record.expiredHoldingCount.toLong())
			put("expiredTailCount", record.expiredTailCount.toLong())
			put("staleReleaseCount", record.staleReleaseCount.toLong())
			put("partialReleaseCount", record.partialReleaseCount.toLong())
			put("capacityShownToDispatcher", record.capacityShownToDispatcher?.toLong())
			put("topologyCapacity", record.topologyCapacity?.toLong())
			put("endTime", record.endTime)
			put("endTimeReached", record.endTimeReached)
			put("endClassification", record.classification.name)
			val performance = record.performance
			put("wallSeconds", performance?.wallSeconds)
			put("simulationSeconds", performance?.simulationSeconds)
			put("realTimeRatio", performance?.realTimeRatio)
			put("routeSearchBudgetExceeded", performance?.routeSearchBudgetExceeded?.toLong())
			put("reservePathCalls", performance?.reservePathCalls?.toLong())
			// Issue #1457 (schema version 14), as RunRecordOutcomes.toRefusedEntryOutcome maps it.
			putJsonArray("refusedEntriesAtRunEnd") {
				record.refusedEntriesAtRunEnd.forEach { entry ->
					add(
						buildJsonObject {
							put("trainId", entry.trainId)
							put("inOut", entry.inOutName)
							put("kind", entry.kind.name)
							put("since", entry.since)
						}
					)
				}
			}
			// Issue #1590 (schema version 25), as RunRecordOutcomes.toStationTrackUseOutcome maps it.
			putJsonArray("stationTrackUses") {
				record.stationTrackUses.forEach { use ->
					add(
						buildJsonObject {
							put("number", use.number.toLong())
							put("trainId", use.trainId)
							put("plannedTrack", use.plannedTrack)
							put("usedTrack", use.usedTrack)
						}
					)
				}
			}
			put("stationTrackDeviations", record.stationTrackDeviations.toLong())
			putRetryCaps(record)
			putThroughRouteCapacityUsed(record)
			// Schema 39 (Issue #1589): the renewal figures, as RunRecord.toRailwayOutcome maps them.
			put("routeRenewals", record.routeRenewals.toLong())
			put("maxRenewalsOfOneRoute", record.maxRenewalsOfOneRoute.toLong())
			put("longestRenewedRouteUnenteredSeconds", record.longestRenewedRouteUnenteredSeconds)
			// Schema 40 (Issue #1627): the refused-entry waits, as RunRecord.toRailwayOutcome maps them.
			put("refusedEntryWaits", record.refusedEntryWaits.toLong())
			put("longestRefusedEntryWaitSeconds", record.longestRefusedEntryWaitSeconds)
			// Schema 53 (Issue #1616): the R40 count, as RunRecord.toRailwayOutcome maps it.
			put(CONFLICT_OVERLAPS_KEY, conflictOverlapsJson(record.conflictOverlaps))
		}

	/**
	 * Issue #1640 (schema version 38), as RunRecordOutcomes maps it: the capacity per through route of
	 * each timetable pair the trains used, keyed `entry>exit` in key order; `null` when none was recorded (a native
	 * run builds no value).
	 */
	private fun JsonObjectBuilder.putThroughRouteCapacityUsed(record: RunRecord) {
		val used = record.throughRouteCapacityUsed
		if (used == null) {
			put("throughRouteCapacityUsed", JsonNull)
			return
		}
		put(
			"throughRouteCapacityUsed",
			buildJsonObject {
				used.forEach { (pair, use) ->
					put(
						pair,
						buildJsonObject {
							put("passengerStopCapacity", use.passengerStopCapacity.toLong())
							put("usableCapacity", use.usableCapacity.toLong())
						}
					)
				}
			}
		)
	}

	/**
	 * Issue #1645 (schema version 36), as RunRecordOutcomes maps it: the entry attempts per train, keyed
	 * `T<n>` in ordinal order, and the cap hits, ordered by train ordinal then cap; an empty list when there is none.
	 */
	private fun JsonObjectBuilder.putRetryCaps(record: RunRecord) {
		put(
			"entryAttemptsByTrain",
			buildJsonObject { record.entryAttemptsByTrain.forEach { (train, attempts) -> put(train, attempts.toLong()) } }
		)
		putJsonArray("capHits") {
			record.capHits.forEach { hit ->
				add(
					buildJsonObject {
						put("train", hit.train)
						put("cap", hit.cap.name)
					}
				)
			}
		}
	}

	private fun stall(record: RunRecord): JsonElement {
		val stall = record.stall ?: return JsonNull
		return buildJsonObject {
			putJsonArray("cycle") { stall.cycle.forEach { add(it) } }
			// Sorted, as the JVM mapping (RunRecordOutcomes.toStallOutcome) sorts it.
			putJsonArray("knot") { stall.knot.sorted().forEach { add(it) } }
			put("persistedTicks", stall.persistedTicks.toLong())
			put("simTime", stall.simTime)
		}
	}

	private fun <K : Enum<K>> countsByName(counts: Map<K, Int>): JsonObject =
		buildJsonObject { counts.forEach { (kind, count) -> put(kind.name, count.toLong()) } }

	private fun JsonObjectBuilder.putZeros(
		name: String,
		keys: List<String>
	) {
		putJsonObject(name) { keys.forEach { put(it, 0L) } }
	}

	private fun JsonObjectBuilder.putAbsent(vararg keys: String) {
		keys.forEach { put(it, JsonNull) }
	}
}
