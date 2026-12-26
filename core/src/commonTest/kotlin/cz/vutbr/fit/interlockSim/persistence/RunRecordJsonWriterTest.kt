/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.persistence

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import assertk.assertions.isTrue
import assertk.assertions.matches
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import cz.vutbr.fit.interlockSim.sim.EntryRefusalKind
import cz.vutbr.fit.interlockSim.sim.FailedReservationKind
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.RefusedEntry
import cz.vutbr.fit.interlockSim.sim.RetryCap
import cz.vutbr.fit.interlockSim.sim.metrics.CapHit
import cz.vutbr.fit.interlockSim.sim.metrics.ConflictOverlapFigures
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsSnapshot
import cz.vutbr.fit.interlockSim.sim.metrics.OverlapEpisodes
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.RunPerformance
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.sim.metrics.RunStall
import cz.vutbr.fit.interlockSim.sim.metrics.StationTrackUse
import cz.vutbr.fit.interlockSim.sim.metrics.ThroughRouteCapacityUse
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import cz.vutbr.fit.interlockSim.util.currentTimeMillisKMP
import cz.vutbr.fit.interlockSim.util.deleteFile
import cz.vutbr.fit.interlockSim.util.directoryExists
import cz.vutbr.fit.interlockSim.util.readTextFile
import cz.vutbr.fit.interlockSim.util.tempDirectory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * The run JSON writer of `:core` (Issue #1327): the end cause, the arm, the snapshot keys and the file
 * layout of a run without an LLM dispatcher. That the JSON is one `DefaultRunSnapshotStore.readAll`
 * reads, and equal to what the JVM path writes for the same run, is pinned in `:desktop-ui`
 * (`RunRecordJsonReadBackTest`), the one module that sees both sides.
 */
class RunRecordJsonWriterTest {
	private val createdPaths = mutableListOf<String>()

	@AfterTest
	fun cleanUp() {
		// Deepest first: the file, then the arm directory, then the runs root.
		createdPaths.reversed().forEach { deleteFile(it) }
		createdPaths.clear()
	}

	private fun record(
		trainsExited: Int = 3,
		endTime: Double = 600.0,
		capacityShownToDispatcher: Int? = 4,
		throughRouteCapacityUsed: Map<String, ThroughRouteCapacityUse>? =
			linkedMapOf("A>B" to ThroughRouteCapacityUse(1, 2), "N-Lib-2>S-Vrs-3" to ThroughRouteCapacityUse(1, 1))
	): RunRecord =
		RunRecord(
			journeysCompleted = trainsExited,
			trainsEntered = 5,
			trainsExited = trainsExited,
			wrongExits = 0,
			maxConcurrentTrains = 2,
			blockTransitions = 41,
			conflicts = 1,
			failedReservations = 2,
			failedReservationsByKind = mapOf(FailedReservationKind.ALL_PATHS_BLOCKED to 2),
			unresolvedAtRunEnd = 0,
			entryFailures = 1,
			entryFailuresByKind = mapOf(MultiTrainLoop.EntryFailureKind.UNKNOWN_IN_OUT to 1),
			stall = RunStall(cycle = listOf("T1", "T2"), knot = setOf("T2", "T1"), persistedTicks = 7, simTime = 512.5),
			expiredHoldingCount = 0,
			expiredTailCount = 0,
			staleReleaseCount = 0,
			partialReleaseCount = 0,
			capacityShownToDispatcher = capacityShownToDispatcher,
			topologyCapacity = 6,
			unfinishedJourneys = 2,
			endTime = endTime,
			endTimeReached = true,
			classification = RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS,
			performance =
				RunPerformance(
					wallSeconds = 1.5,
					simulationSeconds = 600.0,
					realTimeRatio = 400.0,
					routeSearchBudgetExceeded = 0,
					reservePathCalls = 77
				),
			refusedEntriesAtRunEnd = listOf(RefusedEntry("T3", "west_entry_1", EntryRefusalKind.NON_CONTIGUOUS, since = 42.0)),
			stationTrackUses = listOf(StationTrackUse(5, "T1", "k7", "k7"), StationTrackUse(9, "T2", "k1", "k2")),
			entryAttemptsByTrain = linkedMapOf("T1" to 1, "T2" to 3, "T10" to 1),
			capHits = listOf(CapHit("T2", RetryCap.MAX_ENTRY_ATTEMPTS)),
			throughRouteCapacityUsed = throughRouteCapacityUsed
		)

	private fun run(
		record: RunRecord = record(),
		requestedEndTime: Double? = 600.0,
		processFailure: ProcessFailure? = null,
		engineRetryBound: Boolean = false,
		watchdogStop: WatchdogStopCause? = null
	): RecordedRun =
		RecordedRun(
			record = record,
			runId = "native-run-1",
			example = ExampleNames.CERVENY_UJEZD,
			requestedEndTime = requestedEndTime,
			processFailure = processFailure,
			engineRetryBound = engineRetryBound,
			watchdogStop = watchdogStop
		)

	private fun parse(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

	// --- end cause: the rule of Main.classifyRun + DispatcherRunSummaries.starvationAdjusted ---

	@Test
	fun `a run that reached its horizon and let trains out ended naturally`() {
		assertThat(RunRecordJsonWriter.endCause(run())).isEqualTo(RunRecordJsonWriter.END_NATURAL_COMPLETION)
	}

	@Test
	fun `a run that reached its horizon within the tolerance ended naturally`() {
		// The tolerance is max(1 s, 5 % of the horizon): 30 s at 600 s.
		val run = run(record(endTime = 571.0))

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_NATURAL_COMPLETION)
	}

	@Test
	fun `a run that stopped short of its horizon terminated early`() {
		val run = run(record(endTime = 569.0))

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_TERMINATED_EARLY)
	}

	@Test
	fun `a run without a horizon that the host knows ended early terminated early - Issue 1625`() {
		val run = run(requestedEndTime = null).copy(endedEarly = true)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_TERMINATED_EARLY)
	}

	@Test
	fun `a process failure wins over an early end the host knows - Issue 1625`() {
		val run = run(processFailure = FAILURE).copy(endedEarly = true)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
	}

	@Test
	fun `a run that reached its horizon with no train out starved`() {
		val run = run(record(trainsExited = 0))

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_STARVED)
	}

	@Test
	fun `a run that a process failure ended is PROCESS_FAILED even at its horizon - Issue 1112`() {
		val run = run(processFailure = FAILURE)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
	}

	@Test
	fun `a run that the kernel retry bound ended is ENGINE_RETRY_BOUND - Issue 1112`() {
		val run = run(record(endTime = 0.0), engineRetryBound = true)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_ENGINE_RETRY_BOUND)
	}

	@Test
	fun `a run that the idle-work watchdog ended is DISPATCHER_IDLE - Issue 1485`() {
		val run = run(record(endTime = 120.0), watchdogStop = WatchdogStopCause.DISPATCHER_IDLE)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_DISPATCHER_IDLE)
	}

	@Test
	fun `a run that the dispatcher failure bound ended is DISPATCHER_FAILURE_BOUND - Issue 1585`() {
		val run = run(record(endTime = 120.0), watchdogStop = WatchdogStopCause.DISPATCHER_FAILURE_BOUND)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_DISPATCHER_FAILURE_BOUND)
		val json = parse(RunRecordJsonWriter.snapshotJson(run))
		assertThat(json.getValue("endCause").jsonPrimitive.content).isEqualTo("DISPATCHER_FAILURE_BOUND")
		assertThat(json.getValue("completedNaturally").jsonPrimitive.boolean).isEqualTo(false)
	}

	@Test
	fun `a run that the engine-liveness watchdog ended is ENGINE_STALLED - Issue 1485`() {
		val run = run(record(endTime = 120.0), watchdogStop = WatchdogStopCause.ENGINE_STALLED)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_ENGINE_STALLED)
	}

	@Test
	fun `a process failure wins over a watchdog stop - Issue 1485`() {
		val run = run(processFailure = FAILURE, watchdogStop = WatchdogStopCause.DISPATCHER_IDLE)

		assertThat(RunRecordJsonWriter.endCause(run)).isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
	}

	@Test
	fun `a watchdog stop is the WATCHDOG author's one act under the WATCHDOG_STOP row - Issue 1485`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run(watchdogStop = WatchdogStopCause.DISPATCHER_IDLE)))

		assertThat(json.getValue("endCause").jsonPrimitive.content).isEqualTo("DISPATCHER_IDLE")
		assertThat(json.getValue("completedNaturally").jsonPrimitive.boolean).isEqualTo(false)
		assertThat(
			json
				.getValue("countedAutomatics")
				.jsonObject
				.getValue("WATCHDOG_STOP")
				.jsonPrimitive.long
		).isEqualTo(1L)
		assertThat(
			json
				.getValue("actionsByAuthor")
				.jsonObject
				.getValue("WATCHDOG")
				.jsonPrimitive.long
		).isEqualTo(1L)
	}

	@Test
	fun `a process failure that outranks a watchdog stop counts no watchdog act - Issue 1485`() {
		val json =
			parse(
				RunRecordJsonWriter.snapshotJson(run(processFailure = FAILURE, watchdogStop = WatchdogStopCause.DISPATCHER_IDLE))
			)

		assertThat(json.getValue("endCause").jsonPrimitive.content).isEqualTo("PROCESS_FAILED")
		assertNoWatchdogAct(json)
	}

	@Test
	fun `the engine retry bound that outranks a watchdog stop counts no watchdog act - Issue 1485`() {
		val json =
			parse(
				RunRecordJsonWriter.snapshotJson(run(engineRetryBound = true, watchdogStop = WatchdogStopCause.DISPATCHER_IDLE))
			)

		assertThat(json.getValue("endCause").jsonPrimitive.content).isEqualTo("ENGINE_RETRY_BOUND")
		assertNoWatchdogAct(json)
	}

	private fun assertNoWatchdogAct(json: JsonObject) {
		assertThat(
			json
				.getValue("countedAutomatics")
				.jsonObject
				.getValue("WATCHDOG_STOP")
				.jsonPrimitive.long
		).isEqualTo(0L)
		assertThat(
			json
				.getValue("actionsByAuthor")
				.jsonObject
				.getValue("WATCHDOG")
				.jsonPrimitive.long
		).isEqualTo(0L)
	}

	@Test
	fun `the snapshot carries the process failure and its end cause - Issue 1112`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run(processFailure = FAILURE)))

		assertThat(json.getValue("endCause").jsonPrimitive.content).isEqualTo("PROCESS_FAILED")
		assertThat(json.getValue("completedNaturally").jsonPrimitive.boolean).isEqualTo(false)
		val failure = json.getValue("processFailure").jsonObject
		assertThat(failure.getValue("processName").jsonPrimitive.content).isEqualTo("T7")
		assertThat(failure.getValue("exceptionType").jsonPrimitive.content).isEqualTo("SimulationException")
		assertThat(failure.getValue("message").jsonPrimitive.content).isEqualTo("Fault injected into process T7")
		assertThat(failure.getValue("time").jsonPrimitive.content).isEqualTo("120.5")
	}

	@Test
	fun `a run without a process failure writes it as null - Issue 1112`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		assertThat(json.getValue("processFailure")).isEqualTo(JsonNull)
	}

	@Test
	fun `a run without a dispatcher thread writes no join time-out - Issue 1586`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		assertThat(json.getValue("dispatcherJoinTimeoutSeconds")).isEqualTo(JsonNull)
	}

	@Test
	fun `a run without pacing writes no pacing figures - Issue 1618`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		assertThat(json.getValue("pacingRateDistribution")).isEqualTo(JsonNull)
		assertThat(json.getValue("secondsAtMinimumSpeed")).isEqualTo(JsonNull)
	}

	@Test
	fun `a run without a usable horizon counts as having reached it`() {
		assertThat(RunRecordJsonWriter.endCause(run(record(endTime = 1.0), requestedEndTime = null)))
			.isEqualTo(RunRecordJsonWriter.END_NATURAL_COMPLETION)
		assertThat(RunRecordJsonWriter.endCause(run(record(endTime = 1.0), requestedEndTime = 0.0)))
			.isEqualTo(RunRecordJsonWriter.END_NATURAL_COMPLETION)
	}

	// --- arm: the rule of DispatcherRunSummaries.withDispatcherArm ---

	@Test
	fun `a run that recorded a capacity wired the synchronous dispatcher and is rule-based`() {
		assertThat(
			RunRecordJsonWriter.arm(record(capacityShownToDispatcher = 4))
		).isEqualTo(RunRecordJsonWriter.ARM_RULE_BASED)
	}

	@Test
	fun `a run that recorded no capacity had no dispatcher`() {
		assertThat(RunRecordJsonWriter.arm(record(capacityShownToDispatcher = null)))
			.isEqualTo(RunRecordJsonWriter.ARM_NO_DISPATCHER)
	}

	// --- the snapshot JSON ---

	@Test
	fun `the snapshot carries the schema version and the run identity and the end cause`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run(record(trainsExited = 0))))

		assertThat(json.getValue("schemaVersion").jsonPrimitive.int).isEqualTo(RunRecordJsonWriter.SCHEMA_VERSION)
		assertThat(json.getValue("runId").jsonPrimitive.content).isEqualTo("native-run-1")
		assertThat(json.getValue("arm").jsonPrimitive.content).isEqualTo(RunRecordJsonWriter.ARM_RULE_BASED)
		assertThat(json.getValue("example").jsonPrimitive.content).isEqualTo(ExampleNames.CERVENY_UJEZD)
		assertThat(json.getValue("endCause").jsonPrimitive.content).isEqualTo(RunRecordJsonWriter.END_STARVED)
		assertThat(json.getValue("completedNaturally").jsonPrimitive.boolean).isEqualTo(false)
		assertThat(json.getValue("totalTicks").jsonPrimitive.long).isEqualTo(0L)
		assertThat(json.getValue("c7Clean").jsonPrimitive.boolean).isEqualTo(true)
	}

	@Test
	fun `the counted automatics carry the expiry acts by row and add up under the EXPIRY author - Issue 1476`() {
		val acts = record().copy(wholeHoldingExpiryActs = 3, tailExpiryActs = 2, requestExpiryActs = 1)
		val json = parse(RunRecordJsonWriter.snapshotJson(run(acts)))

		val counted = json.getValue("countedAutomatics").jsonObject
		assertThat(counted.keys).isEqualTo(RunRecordJsonWriter.COUNTED_AUTOMATIC_KEYS.toSet())
		assertThat(counted.getValue("EXPIRY_WHOLE_HOLDING").jsonPrimitive.long).isEqualTo(3L)
		assertThat(counted.getValue("EXPIRY_OCCUPYING_TAIL").jsonPrimitive.long).isEqualTo(2L)
		assertThat(counted.getValue("EXPIRY_ON_REQUEST").jsonPrimitive.long).isEqualTo(1L)
		listOf("SWEEP_STALE", "SWEEP_PARTIAL", "SWEEP_PHANTOM", "EMERGENCY_RESTRICTION", "WATCHDOG_STOP").forEach {
			assertThat(counted.getValue(it).jsonPrimitive.long, name = it).isEqualTo(0L)
		}
		val byAuthor = json.getValue("actionsByAuthor").jsonObject
		assertThat(byAuthor.keys).isEqualTo(RunRecordJsonWriter.AUTHOR_KEYS.toSet())
		assertThat(byAuthor.getValue("EXPIRY").jsonPrimitive.long).isEqualTo(6L)
		byAuthor.filterKeys { it != "EXPIRY" }.forEach { (author, count) ->
			assertThat(count.jsonPrimitive.long, name = author).isEqualTo(0L)
		}
	}

	@Test
	fun `the railway outcome carries the renewal figures of the run - Issue 1589`() {
		val renewed =
			record().copy(routeRenewals = 7, maxRenewalsOfOneRoute = 5, longestRenewedRouteUnenteredSeconds = 312.5)
		val outcome = parse(RunRecordJsonWriter.snapshotJson(run(renewed))).getValue("railwayOutcome").jsonObject

		assertThat(outcome.getValue("routeRenewals").jsonPrimitive.long, name = "renewals").isEqualTo(7L)
		assertThat(outcome.getValue("maxRenewalsOfOneRoute").jsonPrimitive.long, name = "max for one route").isEqualTo(5L)
		assertThat(outcome.getValue("longestRenewedRouteUnenteredSeconds").jsonPrimitive.double, name = "longest unentered")
			.isEqualTo(312.5)
	}

	@Test
	fun `the railway outcome carries the refused-entry waits of the run - Issue 1627`() {
		val waited = record().copy(refusedEntryWaits = 3, longestRefusedEntryWaitSeconds = 48.0)
		val outcome = parse(RunRecordJsonWriter.snapshotJson(run(waited))).getValue("railwayOutcome").jsonObject

		assertThat(outcome.getValue("refusedEntryWaits").jsonPrimitive.long, name = "waits").isEqualTo(3L)
		assertThat(outcome.getValue("longestRefusedEntryWaitSeconds").jsonPrimitive.double, name = "longest wait")
			.isEqualTo(48.0)
	}

	@Test
	fun `the railway outcome carries the R40 count of the run - Issue 1616`() {
		val counted =
			record().copy(
				conflictOverlaps =
					ConflictOverlapFigures(
						notEnforcedRoutePairs = OverlapEpisodes(2, 1.5, mapOf("A→B[]|C→D[]" to 2)),
						crossingSectionPairs = OverlapEpisodes(1, 0.25, mapOf("(1,1)-(2,2)|(1,2)-(2,1)" to 1))
					)
			)
		val outcome = parse(RunRecordJsonWriter.snapshotJson(run(counted))).getValue("railwayOutcome").jsonObject

		val overlaps = outcome.getValue("conflictOverlaps").jsonObject
		val routes = overlaps.getValue("notEnforcedRoutePairs").jsonObject
		assertThat(routes.getValue("episodes").jsonPrimitive.long, name = "route episodes").isEqualTo(2L)
		assertThat(routes.getValue("longestEpisodeSeconds").jsonPrimitive.double, name = "longest").isEqualTo(1.5)
		assertThat(routes.getValue("episodesByPair").jsonObject.mapValues { it.value.jsonPrimitive.long }, name = "pairs")
			.isEqualTo(mapOf("A→B[]|C→D[]" to 2L))
		val sections = overlaps.getValue("crossingSectionPairs").jsonObject
		assertThat(sections.getValue("episodes").jsonPrimitive.long, name = "section episodes").isEqualTo(1L)
		assertThat(sections.getValue("longestEpisodeSeconds").jsonPrimitive.double, name = "longest").isEqualTo(0.25)
	}

	@Test
	fun `a run that recorded no R40 count writes it as null - Issue 1616`() {
		val outcome = parse(RunRecordJsonWriter.snapshotJson(run())).getValue("railwayOutcome").jsonObject

		assertThat(outcome.getValue("conflictOverlaps"), name = "not recorded").isEqualTo(JsonNull)
	}

	@Test
	fun `a run without a dispatcher agent writes its command source and silent cycles and unattributed count`() {
		val ruleBased = parse(RunRecordJsonWriter.snapshotJson(run()))
		val noDispatcher = parse(RunRecordJsonWriter.snapshotJson(run(record(capacityShownToDispatcher = null))))

		val source = ruleBased.getValue("commandSource").jsonObject
		assertThat(source.getValue("kind").jsonPrimitive.content).isEqualTo(RunRecordJsonWriter.SOURCE_RULE_BASED)
		assertThat(source.getValue("name").jsonPrimitive.content).isEqualTo("")
		val none = noDispatcher.getValue("commandSource").jsonObject
		assertThat(none.getValue("kind").jsonPrimitive.content).isEqualTo(RunRecordJsonWriter.SOURCE_NONE)
		val silent = ruleBased.getValue("silentCyclesByCause").jsonObject
		assertThat(silent.keys)
			.isEqualTo(
				setOf(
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
			)
		silent.forEach { (cause, count) -> assertThat(count.jsonPrimitive.long, name = cause).isEqualTo(0L) }
		assertThat(ruleBased.getValue("unattributedApplies").jsonPrimitive.long).isEqualTo(0L)
	}

	@Test
	fun `a natural completion is recorded as completed naturally`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		assertThat(json.getValue("completedNaturally").jsonPrimitive.boolean).isEqualTo(true)
	}

	@Test
	fun `the parameters are the JVM rule-based defaults so the report keeps the run in the JVM cell`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		// ruleBasedRunParameters(DispatcherRunConfig.fromProperties()) with no -D property: the shipped
		// dispatcher-defaults.properties values plus the rule-based "no prompt" sentinels.
		val expected =
			buildJsonObject {
				put("tickPeriodMs", 0L)
				put("historyN", 0)
				put("temperature", 0.0)
				put("maxActionsPerTick", 3)
				put("model", "")
				put("seed", JsonNull)
				put("inferenceTimeoutSeconds", 30L)
				put("promptVariant", "")
				put("circuitBreakerFailureThreshold", 3)
				put("circuitBreakerCooldownSeconds", 60.0)
			}
		assertThat(json.getValue("params")).isEqualTo(expected)
	}

	@Test
	fun `the railway outcome carries the run record figures`() {
		val outcome = parse(RunRecordJsonWriter.snapshotJson(run())).getValue("railwayOutcome").jsonObject

		assertThat(outcome.getValue("trainsExited").jsonPrimitive.long).isEqualTo(3L)
		assertThat(outcome.getValue("blockTransitions").jsonPrimitive.long).isEqualTo(41L)
		assertThat(outcome.getValue("capacityShownToDispatcher").jsonPrimitive.long).isEqualTo(4L)
		assertThat(outcome.getValue("endClassification").jsonPrimitive.content)
			.isEqualTo(RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS.name)
		assertThat(outcome.getValue("reservePathCalls").jsonPrimitive.long).isEqualTo(77L)
		assertThat(outcome.getValue("failedReservationsByKind"))
			.isEqualTo(buildJsonObject { put(FailedReservationKind.ALL_PATHS_BLOCKED.name, 2L) })
		val stall = outcome.getValue("stall").jsonObject
		// The JVM mapping sorts the knot (RunRecordOutcomes.toStallOutcome).
		assertThat(stall.getValue("knot").toString()).isEqualTo("""["T1","T2"]""")
		assertThat(stall.getValue("cycle").toString()).isEqualTo("""["T1","T2"]""")
		// Issue #1457 (schema version 14), as RunRecordOutcomes.toRefusedEntryOutcome maps it.
		assertThat(outcome.getValue("refusedEntriesAtRunEnd").toString())
			.isEqualTo("""[{"trainId":"T3","inOut":"west_entry_1","kind":"NON_CONTIGUOUS","since":42.0}]""")
		// Issue #1590 (schema version 25), as RunRecordOutcomes.toStationTrackUseOutcome maps it.
		assertThat(outcome.getValue("stationTrackUses").toString()).isEqualTo(
			"""[{"number":5,"trainId":"T1","plannedTrack":"k7","usedTrack":"k7"},""" +
				"""{"number":9,"trainId":"T2","plannedTrack":"k1","usedTrack":"k2"}]"""
		)
		assertThat(outcome.getValue("stationTrackDeviations").jsonPrimitive.long).isEqualTo(1L)
		// Issue #1645 (schema version 36, provisional), in ordinal order (T2 before T10).
		assertThat(outcome.getValue("entryAttemptsByTrain").toString()).isEqualTo("""{"T1":1,"T2":3,"T10":1}""")
		assertThat(outcome.getValue("capHits").toString()).isEqualTo("""[{"train":"T2","cap":"MAX_ENTRY_ATTEMPTS"}]""")
	}

	@Test
	fun `the railway outcome carries the capacity per through route the trains used - Issue 1640`() {
		val outcome = parse(RunRecordJsonWriter.snapshotJson(run())).getValue("railwayOutcome").jsonObject

		assertThat(outcome.getValue("throughRouteCapacityUsed").toString()).isEqualTo(
			"""{"A>B":{"passengerStopCapacity":1,"usableCapacity":2},""" +
				""""N-Lib-2>S-Vrs-3":{"passengerStopCapacity":1,"usableCapacity":1}}"""
		)
	}

	@Test
	fun `a record without a through-route capacity writes it as null - Issue 1640`() {
		val outcome =
			parse(RunRecordJsonWriter.snapshotJson(run(record(throughRouteCapacityUsed = null))))
				.getValue("railwayOutcome")
				.jsonObject

		assertThat(outcome.getValue("throughRouteCapacityUsed")).isEqualTo(JsonNull)
	}

	/**
	 * Issue #1342 (schema 16): a run without an LLM dispatcher made no LLM calls, so the
	 * generation-cut counter is a measured zero — the same figure a JVM recorder publishes for the
	 * run, which `RunRecordJsonReadBackTest` compares whole.
	 */
	@Test
	fun `the snapshot records the generation-cut counter as a measured zero`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		assertThat(json.getValue("generationCutCycles").jsonPrimitive.long).isEqualTo(0L)
	}

	@Test
	fun `a record without a capacity writes the capacity as absent and not as zero`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run(record(capacityShownToDispatcher = null))))

		assertThat(json.getValue("arm").jsonPrimitive.content).isEqualTo(RunRecordJsonWriter.ARM_NO_DISPATCHER)
		assertThat(json.getValue("railwayOutcome").jsonObject.getValue("capacityShownToDispatcher"))
			.isEqualTo(JsonNull)
	}

	// --- file name and layout: DefaultRunSnapshotStore.write ---

	@Test
	fun `the file name is the timestamp and the sanitised run id`() {
		assertThat(RunRecordJsonWriter.fileName("20261122-101500", "a b/c:d.e_f-g"))
			.isEqualTo("20261122-101500-a_b_c_d.e_f-g.json")
	}

	@Test
	fun `write puts the snapshot under the arm directory of the runs root`() {
		val root = "${tempDirectory().trimEnd('/')}/interlockSim-run-json-${currentTimeMillisKMP()}"
		val run = run(record(capacityShownToDispatcher = null))
		val armDirectory = "$root/no_dispatcher"
		createdPaths += listOf(root, armDirectory)

		val path = RunRecordJsonWriter.write(root, run, "20261122-101500")
		createdPaths += path

		assertThat(path).isEqualTo("$armDirectory/20261122-101500-native-run-1.json")
		assertThat(directoryExists(armDirectory)).isEqualTo(true)
		assertThat(readTextFile(path)).isEqualTo(RunRecordJsonWriter.snapshotJson(run))
		// The temporary name is per write, so no assertion here can name the file that was renamed away.
		// A leftover temporary file not breaking readers is pinned in RunRecordJsonReadBackTest (it
		// plants a *.tmp beside a native run JSON), and two writers never share one: the pin below.
	}

	@Test
	fun `each write gets its own temporary name so concurrent writers never share one`() {
		val target = "runs/no_dispatcher/20261122-101500-native-run-1.json"

		val first = RunRecordJsonWriter.temporaryPath(target)

		assertThat(first, name = "first temp path beside its target").startsWith(target)
		assertThat(first, name = "a second temp path of the same target")
			.isNotEqualTo(RunRecordJsonWriter.temporaryPath(target))
	}

	@Test
	fun `a new run id is a random UUID like the JVM default`() {
		val first = RunRecordJsonWriter.newRunId()

		assertThat(first).matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
		assertThat(RunRecordJsonWriter.newRunId()).isNotEqualTo(first)
	}

	@Test
	fun `the schema version is a number the store accepts`() {
		// The number itself is pinned in one place, DispatcherRunSnapshotTest; RunRecordJsonReadBackTest holds
		// this writer's version to DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION (Issue #1485 renumbering recipe).
		assertThat(JsonPrimitive(RunRecordJsonWriter.SCHEMA_VERSION).int).isEqualTo(56)
	}

	@Test
	fun `a native run writes its traffic seed and no timetable keys - Issue 1641`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run().copy(traffic = TrafficIdentity.generator(0L))))

		assertThat(json.getValue("trafficSeed").jsonPrimitive.long).isEqualTo(0L)
		RunRecordJsonWriter.TIMETABLE_KEYS.forEach { key ->
			assertThat(json.getValue(key), name = "value of $key").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `a timetable run writes the revision and the level and the range by name - Issue 1641`() {
		val traffic = TrafficIdentity.timetable(1L, PrahaPeakTimetable.Level.PEAK, ArrivalDisturbance.Normal(1L))
		val json = parse(RunRecordJsonWriter.snapshotJson(run().copy(traffic = traffic)))

		assertThat(json.getValue("trafficSeed").jsonPrimitive.long).isEqualTo(1L)
		assertThat(json.getValue("timetableRevision").jsonPrimitive.int).isEqualTo(PrahaPeakTimetable.REVISION)
		assertThat(json.getValue("timetableLevel").jsonPrimitive.content).isEqualTo("PEAK")
		assertThat(json.getValue("disturbanceRange").jsonPrimitive.content).isEqualTo("NORMAL")
	}

	@Test
	fun `a run with no known traffic writes the four traffic keys as null - Issue 1641`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		(listOf("trafficSeed") + RunRecordJsonWriter.TIMETABLE_KEYS).forEach { key ->
			assertThat(json.getValue(key), name = "value of $key").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `the minimal engine-stall JSON carries the traffic seed too - Issue 1641`() {
		val latest =
			MetricsSnapshot(
				time = 42.0,
				conflictCount = 0,
				completedTrains = 0,
				throughput = 0.0,
				totalWaitSeconds = 0.0,
				averageWaitSeconds = 0.0,
				occupiedBlocks = 0,
				totalBlocks = 0,
				utilization = 0.0
			)
		val json =
			parse(
				RunRecordJsonWriter.engineStalledJson(
					StalledRun(
						"native-run-1",
						ExampleNames.CERVENY_UJEZD,
						simTime = 42.0,
						latest,
						capacityShownToDispatcher = 2,
						traffic = TrafficIdentity.generator(0L)
					)
				)
			)

		assertThat(json.getValue("trafficSeed").jsonPrimitive.long).isEqualTo(0L)
		RunRecordJsonWriter.TIMETABLE_KEYS.forEach { key ->
			assertThat(json.getValue(key), name = "value of $key").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `a run without an in-run FATAL capture writes both FATAL capture keys as null and never zero - Issue 1625`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		RunRecordJsonWriter.FATAL_CAPTURE_KEYS.forEach { key ->
			assertThat(json.containsKey(key), name = "key $key").isTrue()
			assertThat(json.getValue(key), name = "value of $key").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `a run with an in-run FATAL capture writes its count and its first message - Issue 1625`() {
		val message = "SimulationException[FATAL]: Fault injected into process T-fault at time 5.0"
		val json =
			parse(
				RunRecordJsonWriter.snapshotJson(
					run().copy(capturedFatalSimExceptionCount = 0L, capturedFatalSimExceptionFirstMessage = null)
				)
			)
		val failed =
			parse(
				RunRecordJsonWriter.snapshotJson(
					run().copy(capturedFatalSimExceptionCount = 2L, capturedFatalSimExceptionFirstMessage = message)
				)
			)

		assertThat(json.getValue("capturedFatalSimExceptionCount").jsonPrimitive.long, name = "clean count").isEqualTo(0L)
		assertThat(failed.getValue("capturedFatalSimExceptionCount").jsonPrimitive.long, name = "count").isEqualTo(2L)
		assertThat(failed.getValue("capturedFatalSimExceptionFirstMessage").jsonPrimitive.content, name = "first")
			.isEqualTo(message)
	}

	@Test
	fun `the minimal engine-stall JSON of a JVM sim run carries its FATAL capture - Issue 1625`() {
		val stalled =
			StalledRun("sim-run-1", "sim-vyhybna.xml", simTime = 42.0, stallSnapshot(), capacityShownToDispatcher = null)
				.copy(capturedFatalSimExceptionCount = 1L, capturedFatalSimExceptionFirstMessage = "X[FATAL]: y")
		val json = parse(RunRecordJsonWriter.engineStalledJson(stalled))

		assertThat(json.getValue("capturedFatalSimExceptionCount").jsonPrimitive.long, name = "count").isEqualTo(1L)
		assertThat(json.getValue("capturedFatalSimExceptionFirstMessage").jsonPrimitive.content, name = "first")
			.isEqualTo("X[FATAL]: y")
	}

	@Test
	fun `a run without a JVM writes the Java runtime version as null - Issue 1823`() {
		val stalled = StalledRun("native-run-1", null, simTime = 42.0, stallSnapshot(), capacityShownToDispatcher = null)

		listOf(RunRecordJsonWriter.snapshotJson(run()), RunRecordJsonWriter.engineStalledJson(stalled)).forEach { text ->
			val json = parse(text)
			assertThat(json.containsKey("javaRuntimeVersion"), name = "key javaRuntimeVersion").isTrue()
			assertThat(json.getValue("javaRuntimeVersion"), name = "native value").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `a JVM run writes its Java runtime version at a normal end and at an engine stall - Issue 1823`() {
		val version = "25.0.5.1+2-LTS"
		val stalled =
			StalledRun("sim-run-1", "sim-vyhybna.xml", simTime = 42.0, stallSnapshot(), capacityShownToDispatcher = null)
				.copy(javaRuntimeVersion = version)
		val ended = run().copy(javaRuntimeVersion = version)

		listOf(RunRecordJsonWriter.snapshotJson(ended), RunRecordJsonWriter.engineStalledJson(stalled)).forEach { text ->
			assertThat(parse(text).getValue("javaRuntimeVersion").jsonPrimitive.content).isEqualTo(version)
		}
	}

	private fun stallSnapshot(): MetricsSnapshot =
		MetricsSnapshot(
			time = 42.0,
			conflictCount = 0,
			completedTrains = 0,
			throughput = 0.0,
			totalWaitSeconds = 0.0,
			averageWaitSeconds = 0.0,
			occupiedBlocks = 0,
			totalBlocks = 0,
			utilization = 0.0
		)

	@Test
	fun `the minimal engine-stall JSON writes both FATAL capture keys as null - Issue 1625`() {
		val latest =
			MetricsSnapshot(
				time = 42.0,
				conflictCount = 0,
				completedTrains = 0,
				throughput = 0.0,
				totalWaitSeconds = 0.0,
				averageWaitSeconds = 0.0,
				occupiedBlocks = 0,
				totalBlocks = 0,
				utilization = 0.0
			)
		val json =
			parse(
				RunRecordJsonWriter.engineStalledJson(
					StalledRun("native-run-1", ExampleNames.CERVENY_UJEZD, simTime = 42.0, latest, capacityShownToDispatcher = 2)
				)
			)

		RunRecordJsonWriter.FATAL_CAPTURE_KEYS.forEach { key ->
			assertThat(json.getValue(key), name = "value of $key").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `a run without the routing thread writes every queue depth key as null - Issue 1624`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		RunRecordJsonWriter.QUEUE_DEPTH_KEYS.forEach { key ->
			assertThat(json.containsKey(key), name = "key $key").isTrue()
			assertThat(json.getValue(key), name = "value of $key").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `a run without the routing thread writes every command stream key as null - Issue 1482`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))

		RunRecordJsonWriter.COMMAND_STREAM_KEYS.forEach { key ->
			assertThat(json.containsKey(key), name = "key $key").isTrue()
			assertThat(json.getValue(key), name = "value of $key").isEqualTo(JsonNull)
		}
	}

	@Test
	fun `a run without a dispatcher agent writes every typed denial key as zero in enum order - Issue 1464`() {
		val json = parse(RunRecordJsonWriter.snapshotJson(run()))
		val commitRefusals =
			DenialCode.entries
				.filter {
					it.stage == DenialStage.COMMIT && it != DenialCode.STALE_SNAPSHOT && it != DenialCode.RELEASE_REFUSED
				}.map { it.name }
		val geometricDetails =
			(GeometricReason.entries.map { it.name } + "UNCLASSIFIED").map { "GEOMETRICALLY_IMPOSSIBLE/$it" }
		val expected =
			mapOf(
				"denialsByCode" to DenialCode.entries.map { it.name },
				"denialsByClass" to DenialClass.entries.map { it.name },
				"denialsByCodeAndDetail" to geometricDetails,
				"commitRefusalsByCode" to commitRefusals,
				// Schema 23 (Issue #1572): the refusals at translation, by code and by author.
				"translationRefusalsByCode" to DenialCode.entries.map { it.name },
				"translationRefusalsByAuthor" to RunRecordJsonWriter.AUTHOR_KEYS
			)

		expected.forEach { (key, names) ->
			val counts = json.getValue(key).jsonObject
			assertThat(counts.keys.toList(), name = "$key keys").isEqualTo(names)
			counts.forEach { (name, count) -> assertThat(count.jsonPrimitive.long, name = "$key $name").isEqualTo(0L) }
		}
		assertThat(commitRefusals.size, name = "commit refusal codes").isEqualTo(COMMIT_REFUSAL_CODES)
		assertThat(json.getValue("staleRefusals").jsonPrimitive.long, name = "staleRefusals").isEqualTo(0L)
		// Schema 21 (Issue #1481): every author key, zero, in the order of the authors.
		val staleByAuthor = json.getValue("staleRefusalsByAuthor").jsonObject
		assertThat(
			staleByAuthor.keys.toList(),
			name = "staleRefusalsByAuthor keys"
		).isEqualTo(RunRecordJsonWriter.AUTHOR_KEYS)
		assertThat(
			staleByAuthor.values
				.map {
					it.jsonPrimitive.long
				}.toSet(),
			name = "staleRefusalsByAuthor"
		).isEqualTo(setOf(0L))
		assertThat(json.getValue("denials").jsonArray.size, name = "denials").isEqualTo(0)
		// Schema 55 (Issue #1729): the operator row counts, apart from the OPERATOR author totals, zero here.
		listOf("operatorApproved", "operatorExpired", "operatorApprovedStale", "operatorExpiredStale").forEach {
			assertThat(json.getValue(it).jsonPrimitive.long, name = it).isEqualTo(0L)
		}
	}

	@Test
	fun `the minimal run JSON of an engine stall carries its cause and stall time and identity and watchdog act`() {
		val latest =
			MetricsSnapshot(
				time = 42.0,
				conflictCount = 1,
				completedTrains = 2,
				throughput = 0.0,
				totalWaitSeconds = 0.0,
				averageWaitSeconds = 0.0,
				occupiedBlocks = 0,
				totalBlocks = 0,
				utilization = 0.0,
				unresolvedAtRunEndCount = 3
			)

		val json =
			parse(
				RunRecordJsonWriter.engineStalledJson(
					StalledRun("native-run-1", ExampleNames.CERVENY_UJEZD, simTime = 42.0, latest, capacityShownToDispatcher = 2)
				)
			)

		assertThat(json.getValue("runId").jsonPrimitive.content).isEqualTo("native-run-1")
		assertThat(json.getValue("arm").jsonPrimitive.content).isEqualTo(RunRecordJsonWriter.ARM_RULE_BASED)
		assertThat(json.getValue("endCause").jsonPrimitive.content).isEqualTo(RunRecordJsonWriter.END_ENGINE_STALLED)
		assertThat(json.getValue("completedNaturally").jsonPrimitive.boolean).isEqualTo(false)
		val outcome = json.getValue("railwayOutcome").jsonObject
		assertThat(outcome.getValue("endTime").jsonPrimitive.content).isEqualTo("42.0")
		assertThat(outcome.getValue("endTimeReached").jsonPrimitive.boolean).isEqualTo(false)
		assertThat(outcome.getValue("journeysCompleted").jsonPrimitive.long).isEqualTo(2L)
		assertThat(outcome.getValue("unresolvedAtRunEnd").jsonPrimitive.long).isEqualTo(3L)
		assertThat(outcome.containsKey("trainsExited"), name = "an unmeasured figure").isEqualTo(false)
		assertThat(
			json
				.getValue("actionsByAuthor")
				.jsonObject
				.getValue("WATCHDOG")
				.jsonPrimitive.long
		).isEqualTo(1L)
		assertThat(
			json
				.getValue("countedAutomatics")
				.jsonObject
				.getValue("WATCHDOG_STOP")
				.jsonPrimitive.long
		).isEqualTo(1L)
		assertThat(json.getValue("processFailure"), name = "process failure").isEqualTo(JsonNull)
		assertThat(json.getValue("dispatcherJoinTimeoutSeconds"), name = "join time-out").isEqualTo(JsonNull)
		assertThat(json.getValue("pacingRateDistribution"), name = "pacing distribution").isEqualTo(JsonNull)
		assertThat(json.getValue("secondsAtMinimumSpeed"), name = "seconds at the minimum").isEqualTo(JsonNull)
	}

	private companion object {
		/** The commit codes of #1463 without STALE_SNAPSHOT and RELEASE_REFUSED: a guard against a vacuous filter. */
		const val COMMIT_REFUSAL_CODES = 13

		val FAILURE = ProcessFailure("T7", "SimulationException", "Fault injected into process T7", 120.5)
	}
}
