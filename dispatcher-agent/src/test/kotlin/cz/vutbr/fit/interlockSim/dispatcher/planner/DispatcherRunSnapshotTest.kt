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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsOnly
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Unit tests for [DispatcherRunSnapshot], covering the typed convenience view extension
 * functions, the `ticksByOutcome.values.sum() == totalTicks` constructor invariant, and the
 * SP2c.11 schema-version-2 railway-outcome fields and their JSON round-trip.
 *
 * @since Issue #845 (SP2c.22 — run identity and per-run JSON persistence)
 */
class DispatcherRunSnapshotTest {
	private fun snapshotWith(
		ticksByOutcome: Map<String, Long> = mapOf(TickOutcome.LLM_ACTIONS.name to 1L),
		totalTicks: Long = 1L,
		timeoutNoOpByCause: Map<String, Long> = mapOf(TimeoutNoOpCause.DEADLINE_MISS.name to 0L),
		rejectionsByCode: Map<String, Long> = mapOf(RejectionCode.UNKNOWN_TRAIN.name to 2L),
		applyFailuresByCode: Map<String, Long> = mapOf(ApplyFailureCode.ALL_PATHS_BLOCKED.name to 3L),
		actionsByAuthor: Map<String, Long> = mapOf(ActionAuthor.LLM.name to 4L),
		railwayOutcome: RailwayOutcome = RailwayOutcome.UNMEASURED,
		loggedFatalSimExceptionCount: Long? = null,
		loggedFatalSimExceptionFirstMessage: String? = null
	): DispatcherRunSnapshot =
		DispatcherRunSnapshot(
			runId = "typed-view-001",
			arm = DispatcherArm.RULE_BASED,
			params =
				RunParameters(
					tickPeriodMs = 500L,
					historyN = 10,
					temperature = 0.0,
					maxActionsPerTick = 3,
					model = "",
					seed = null
				),
			totalTicks = totalTicks,
			ticksByOutcome = ticksByOutcome,
			timeoutNoOpByCause = timeoutNoOpByCause,
			llmSuccessRate = 1.0,
			actionableTickRate = 1.0,
			noOpRate = 0.0,
			invalidOutputRate = 0.0,
			repairSuccessRate = 0.0,
			emittedByActionType = emptyMap(),
			rejectionsByCode = rejectionsByCode,
			applyFailuresByCode = applyFailuresByCode,
			validAt1 = 0.0,
			correctAt1 = null,
			oracleAgreementAt1 = null,
			latencyP50Ms = 0L,
			latencyP95Ms = 0L,
			latencyMaxMs = 0L,
			actionsByAuthor = actionsByAuthor,
			unattributedApplies = 0L,
			terminalFallbackEngaged = false,
			terminalFallbackTickIndex = null,
			c7Clean = true,
			completedNaturally = true,
			endCause = RunEndCause.NATURAL_COMPLETION,
			railwayOutcome = railwayOutcome,
			loggedFatalSimExceptionCount = loggedFatalSimExceptionCount,
			loggedFatalSimExceptionFirstMessage = loggedFatalSimExceptionFirstMessage
		)

	@Test
	fun `ticksByOutcomeTyped restores TickOutcome enum keys`() {
		val snap = snapshotWith(ticksByOutcome = mapOf(TickOutcome.LLM_ACTIONS.name to 1L))
		val typed = snap.ticksByOutcomeTyped()
		assertThat(typed.keys).containsOnly(TickOutcome.LLM_ACTIONS)
		assertThat(typed[TickOutcome.LLM_ACTIONS]).isEqualTo(1L)
	}

	@Test
	fun `timeoutNoOpByCauseTyped restores TimeoutNoOpCause enum keys`() {
		val snap = snapshotWith(timeoutNoOpByCause = mapOf(TimeoutNoOpCause.DEADLINE_MISS.name to 5L))
		val typed = snap.timeoutNoOpByCauseTyped()
		assertThat(typed.keys).containsOnly(TimeoutNoOpCause.DEADLINE_MISS)
		assertThat(typed[TimeoutNoOpCause.DEADLINE_MISS]).isEqualTo(5L)
	}

	@Test
	fun `rejectionsByCodeTyped restores RejectionCode enum keys`() {
		val snap = snapshotWith(rejectionsByCode = mapOf(RejectionCode.UNKNOWN_TRAIN.name to 2L))
		val typed = snap.rejectionsByCodeTyped()
		assertThat(typed.keys).containsOnly(RejectionCode.UNKNOWN_TRAIN)
		assertThat(typed[RejectionCode.UNKNOWN_TRAIN]).isEqualTo(2L)
	}

	@Test
	fun `applyFailuresByCodeTyped restores ApplyFailureCode enum keys`() {
		val snap = snapshotWith(applyFailuresByCode = mapOf(ApplyFailureCode.ALL_PATHS_BLOCKED.name to 3L))
		val typed = snap.applyFailuresByCodeTyped()
		assertThat(typed.keys).containsOnly(ApplyFailureCode.ALL_PATHS_BLOCKED)
		assertThat(typed[ApplyFailureCode.ALL_PATHS_BLOCKED]).isEqualTo(3L)
	}

	@Test
	fun `actionsByAuthorTyped restores ActionAuthor enum keys`() {
		val snap = snapshotWith(actionsByAuthor = mapOf(ActionAuthor.LLM.name to 4L))
		val typed = snap.actionsByAuthorTyped()
		assertThat(typed.keys).containsOnly(ActionAuthor.LLM)
		assertThat(typed[ActionAuthor.LLM]).isEqualTo(4L)
	}

	@Test
	fun `constructor rejects ticksByOutcome that does not sum to totalTicks`() {
		assertFailure {
			snapshotWith(ticksByOutcome = mapOf(TickOutcome.LLM_ACTIONS.name to 2L), totalTicks = 1L)
		}.isInstanceOf(IllegalArgumentException::class)
			.hasMessage("ticksByOutcome.values.sum()=2 must equal totalTicks=1")
	}

	// ── endCause vocabulary (Issue #909, SP2c — TERMINATED_EARLY vs TIMEOUT_ABORT) ────────────

	/**
	 * The new [RunEndCause.TERMINATED_EARLY] value (Issue #909) must survive encode→decode so a run
	 * whose event queue drained early is not silently re-filed under a different cause on reload.
	 * `snapshotWith` defaults to [RunEndCause.NATURAL_COMPLETION], so this pins the new value
	 * specifically rather than re-testing the default.
	 */
	@Test
	fun `serialization round-trips a snapshot whose endCause is TERMINATED_EARLY`() {
		val snap = snapshotWith().copy(endCause = RunEndCause.TERMINATED_EARLY, completedNaturally = false)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"endCause\": \"TERMINATED_EARLY\"")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.endCause).isEqualTo(RunEndCause.TERMINATED_EARLY)
		assertThat(decoded.completedNaturally).isEqualTo(false)
	}

	/**
	 * Issue #1112 (schema version 18): the two new end causes and the process failure survive encode→decode,
	 * and a file without the `processFailure` key decodes with it absent.
	 */
	@Test
	fun `serialization round-trips the process failure and both new end causes - Issue 1112`() {
		val failure = ProcessFailure("T4", "SimulationException", "Fault injected by the test", 42.5)
		val failed =
			snapshotWith().copy(endCause = RunEndCause.PROCESS_FAILED, completedNaturally = false, processFailure = failure)
		val bound = snapshotWith().copy(endCause = RunEndCause.ENGINE_RETRY_BOUND, completedNaturally = false)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), failed)
		assertThat(encoded).contains("\"endCause\": \"PROCESS_FAILED\"")
		assertThat(encoded).contains("\"processName\": \"T4\"")
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.processFailure).isEqualTo(failure)
		val decodedBound =
			json.decodeFromString(
				DispatcherRunSnapshot.serializer(),
				json.encodeToString(DispatcherRunSnapshot.serializer(), bound)
			)
		assertThat(decodedBound.endCause).isEqualTo(RunEndCause.ENGINE_RETRY_BOUND)
		assertThat(decodedBound.processFailure).isNull()
	}

	/**
	 * Issue #930 (schema version 7). A starved run reached its horizon, so the only thing telling
	 * the aggregator not to count it is this enum value. If it did not survive encode→decode, the
	 * run would reload as some other cause and the fix would be silently undone on disk.
	 */
	@Test
	fun `serialization round-trips a snapshot whose endCause is STARVED`() {
		val snap =
			snapshotWith(railwayOutcome = RailwayOutcome(journeysCompleted = 0L, trainsExited = 0L))
				.copy(endCause = RunEndCause.STARVED, completedNaturally = false)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"endCause\": \"STARVED\"")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.endCause).isEqualTo(RunEndCause.STARVED)
		assertThat(decoded.completedNaturally).isEqualTo(false)
	}

	// ── Schema version and railway outcomes (Issue #834, SP2c.11) ────────────

	@Test
	fun `the current schema version is the one introducing the Java runtime version`() {
		assertThat(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_JAVA_RUNTIME_VERSION)
		// Issue #1823: the Java runtime version follows #1729's operator row counts.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_JAVA_RUNTIME_VERSION)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_ROW_COUNTS + 1)
		// Issue #1729 (provisional 55): the operator row counts follow #1714's failed-after-emission counts.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_ROW_COUNTS)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_FAILED_AFTER_EMISSION + 1)
		// Issue #1714 (provisional 54): the failed-after-emission counts follow #1616's R40 count.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_FAILED_AFTER_EMISSION)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CONFLICT_OVERLAPS + 1)
		// Issue #1616 (provisional 53): the R40 count follows #1619's operatorRejected.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CONFLICT_OVERLAPS)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_REJECTED + 1)
		// Issue #1619 (provisional 52): operatorRejected follows #1624's queue depths.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_REJECTED)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_QUEUE_DEPTHS + 1)
		// Issue #1624: the queue depths follow #1625's FATAL capture.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_QUEUE_DEPTHS).isEqualTo(51)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_QUEUE_DEPTHS)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_FATAL_CAPTURE + 1)
		// Issue #1625: the in-run FATAL capture follows #1618's pacing figures.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_FATAL_CAPTURE)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_PACING + 1)
		// Issue #1618: the pacing figures follow #1249's YOUR_ROUTES cut.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_PACING)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_YOUR_ROUTES + 1)
		// Issue #1249: the YOUR_ROUTES key of promptPartCuts follows #1637's prompt budget.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_YOUR_ROUTES)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_PROMPT_BUDGET + 1)
		// Issue #1637: the prompt tokens and the part cuts follow #1639's renewal cycles.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_PROMPT_BUDGET)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_RENEWAL_CYCLES + 1)
		// Issue #1639: the per-cycle renewal figures follow #1588's tool surface.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_RENEWAL_CYCLES)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_TOOL_SURFACE + 1)
		// Issue #1588: the tool surface follows #1586's join time-out.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_TOOL_SURFACE)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_JOIN_TIMEOUT + 1)
		// Issue #1586: the join time-out follows #1585's failure bound.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_JOIN_TIMEOUT)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_FAILURE_BOUND + 1)
		// Issue #1585: the failure bound's end cause follows #1635's SP11 causes.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_FAILURE_BOUND)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES + 1)
		// Issue #1635: the SP11 causes follow #1413's silent failure causes.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES + 1)
		// Issue #1413: the silent failure causes follow #1627's refused-entry waits.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SILENT_FAILURE_CAUSES)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_REFUSED_ENTRY_WAITS + 1)
		// Issue #1627: the refused-entry waits follow #1589's route renewals.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_REFUSED_ENTRY_WAITS)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_ROUTE_RENEWALS + 1)
		// Issue #1589: provisional 27, the chain-Y join renumbers it; it lands after #1640's through-route capacity.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_ROUTE_RENEWALS)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_THROUGH_ROUTE_CAPACITY + 1)
		// Issue #1640: schema 38, right after #1641's traffic identity.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_THROUGH_ROUTE_CAPACITY)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_TRAFFIC_IDENTITY + 1)
		// Issue #1641: schema 37, after #1645's retry caps.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_TRAFFIC_IDENTITY)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_RETRY_CAPS + 1)
		// Issue #1645: schema 36.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_RETRY_CAPS).isEqualTo(36)
		// Issue #1587: the declared model profile follows #1590's planned stops.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_DECLARED_MODEL_PROFILE)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_PLANNED_STOPS + 1)
		// Issue #1590: the planned stops follow #1484's emergency channel.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_PLANNED_STOPS)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_EMERGENCY_CHANNEL + 1)
		// Issue #1484: the emergency channel follows #1572's refusals at translation.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_EMERGENCY_CHANNEL)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_TRANSLATION_REFUSALS + 1)
		// Issue #1572: the refusals at translation follow #1482's command stream.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_TRANSLATION_REFUSALS)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_COMMAND_STREAM + 1)
		// Issue #1482: the command stream follows #1481's stale refusals by author.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_COMMAND_STREAM)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_STALE_REFUSALS_BY_AUTHOR + 1)
		// Issue #1481: the stale refusals by author follow #1485's watchdog end causes.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_STALE_REFUSALS_BY_AUTHOR)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_WATCHDOG_END_CAUSES + 1)
		// Issue #1485: later than #1464's typed denials, which followed #1112's process failure.
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_WATCHDOG_END_CAUSES)
			.isEqualTo(SCHEMA_VERSION_WITH_TYPED_DENIALS + 1)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_TYPED_DENIALS)
			.isEqualTo(SCHEMA_VERSION_WITH_TYPED_DENIALS)
		assertThat(SCHEMA_VERSION_WITH_TYPED_DENIALS).isEqualTo(SCHEMA_VERSION_WITH_PROCESS_FAILURE + 1)
		assertThat(SCHEMA_VERSION_WITH_PROCESS_FAILURE).isEqualTo(SCHEMA_VERSION_WITH_CLEAN_RUN_RULE + 1)
		assertThat(SCHEMA_VERSION_WITH_CLEAN_RUN_RULE).isEqualTo(SCHEMA_VERSION_WITH_GENERATION_CUT + 1)
		assertThat(SCHEMA_VERSION_WITH_GENERATION_CUT).isEqualTo(SCHEMA_VERSION_WITH_MODEL_PROFILE + 1)
		assertThat(SCHEMA_VERSION_WITH_MODEL_PROFILE).isEqualTo(SCHEMA_VERSION_WITH_REFUSED_ENTRIES + 1)
		assertThat(SCHEMA_VERSION_WITH_REFUSED_ENTRIES).isEqualTo(SCHEMA_VERSION_WITH_PERFORMANCE_ROW + 1)
	}

	/** Issue #1457 (schema version 14): the refused entries at run end survive the round-trip. */
	@Test
	fun `serialization round-trips the refused entries at run end`() {
		val refused = RefusedEntryOutcome(trainId = "Train #10", inOut = "east_exit_1", kind = "NON_CONTIGUOUS", since = 2.0)
		val snap = snapshotWith(railwayOutcome = RailwayOutcome(refusedEntriesAtRunEnd = listOf(refused)))

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)

		assertThat(decoded.railwayOutcome.refusedEntriesAtRunEnd).isEqualTo(listOf(refused))
	}

	/** Issue #1457: a version 13 file has no refused-entry key; it decodes with the figure absent, not empty. */
	@Test
	fun `a railway outcome without the refused entries decodes them as not measured`() {
		val decoded = json.decodeFromString(RailwayOutcome.serializer(), "{\"trainsExited\": 3}")

		assertThat(decoded.refusedEntriesAtRunEnd).isNull()
	}

	/** Issue #1342 (schema version 15): the model profile's tag, Modelfile hash and num_predict survive. */
	@Test
	fun `serialization round-trips the model profile`() {
		val profile = ModelProfileRecord(tag = "qwen2.5:7b-capped", modelfileSha256 = "ab".repeat(32), numPredict = 2048)
		val snap = snapshotWith().copy(modelProfile = profile)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"modelfileSha256\": \"${"ab".repeat(32)}\"")
		assertThat(encoded).contains("\"numPredict\": 2048")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.modelProfile).isEqualTo(profile)
	}

	/**
	 * Fix round 2 (#1587, reviewer Minor 7): a full record survives the round trip through the writer and the reader
	 * with every declared value in place — the strip recipe above is not free to lose one.
	 */
	@Test
	fun `serialization round-trips the declared model profile record`() {
		val profile =
			ModelProfileRecord(
				tag = "qwen2.5:7b-capped",
				modelfileSha256 = "ab".repeat(32),
				numPredict = 2048,
				profileId = "qwen25-7b-instruct",
				think = true,
				numCtx = 16_384L,
				toolMode = "INLINED_TOOL_CALLS",
				maxAgentIterations = 20,
				expectedP95CycleLatencySeconds = 36.0,
				idleBoundSimSeconds = 450.0,
				warningLeadTimeSimSeconds = 45.0,
				profileMatch = true,
				profileOverrides = listOf("temperature"),
				minimumPacedSpeed = 0.1
			)
		val snap = snapshotWith().copy(modelProfile = profile)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)

		assertThat(json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded).modelProfile).isEqualTo(profile)
	}

	/**
	 * A version 25 file has a model profile record with the measured part only (Issue #1342 wrote it before Issue
	 * #1587 declared the values): it loads with the declared keys absent — the measured part kept — the same way a
	 * file before schema 15 has no record at all. The minus-new-keys recipe of `Schema13RunRecordLoadsTest`.
	 */
	@Test
	fun `a version-25 model profile without the declared keys loads with them absent`() {
		val measured = ModelProfileRecord(tag = "qwen2.5:7b-capped", modelfileSha256 = "ab".repeat(32), numPredict = 2048)
		val current =
			json
				.parseToJsonElement(
					json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith().copy(modelProfile = measured))
				).jsonObject
		val legacyProfile = JsonObject(current.getValue("modelProfile").jsonObject - DECLARED_PROFILE_KEYS)
		val legacy =
			JsonObject(
				current +
					("schemaVersion" to JsonPrimitive(SCHEMA_VERSION_WITH_PLANNED_STOPS)) +
					("modelProfile" to legacyProfile)
			)

		val decoded = json.decodeFromJsonElement(DispatcherRunSnapshot.serializer(), legacy)

		assertThat(decoded.schemaVersion, name = "schema").isEqualTo(SCHEMA_VERSION_WITH_PLANNED_STOPS)
		assertThat(decoded.modelProfile, name = "the measured part kept").isEqualTo(measured)
	}

	/**
	 * A version 48 file has no `minimumPacedSpeed` in its model profile record (Issue #1618 added it with the pacing
	 * figures): it loads with the value absent and the other declared values kept.
	 */
	@Test
	fun `a version-48 model profile without the minimum paced speed loads with it absent`() {
		val declared =
			ModelProfileRecord(
				tag = "qwen2.5:7b-capped",
				modelfileSha256 = "ab".repeat(32),
				numPredict = 2048,
				profileId = "qwen25-7b-instruct",
				minimumPacedSpeed = 0.1
			)
		val current =
			json
				.parseToJsonElement(
					json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith().copy(modelProfile = declared))
				).jsonObject
		assertThat(current.getValue("modelProfile").jsonObject.keys, name = "written").contains("minimumPacedSpeed")
		val legacyProfile = JsonObject(current.getValue("modelProfile").jsonObject - "minimumPacedSpeed")
		val legacy =
			JsonObject(
				current +
					("schemaVersion" to JsonPrimitive(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_YOUR_ROUTES)) +
					("modelProfile" to legacyProfile)
			)

		val decoded = json.decodeFromJsonElement(DispatcherRunSnapshot.serializer(), legacy)

		assertThat(decoded.modelProfile, name = "the other values kept").isEqualTo(declared.copy(minimumPacedSpeed = null))
	}

	/**
	 * Issue #1531: moving the model-profile read off the example constructor changes when the
	 * profile is read, not what the run JSON stores. A tripwire: a bump belongs to a change of the
	 * stored shape, with its KDoc history entry. Issue #1823 made the last bump (the Java runtime
	 * version); its pinned constant holds the number (renumbering recipe of the #1485 ruling).
	 */
	@Test
	fun `the run JSON schema stays at the version of the Java runtime version`() {
		assertThat(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
			.isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_JAVA_RUNTIME_VERSION)
	}

	/** Issue #1635: the reply stats are a measured zero for an LLM arm with no reply, and absent for the others. */
	@Test
	fun `the Ollama reply stats are present for an LLM arm and absent for a rule-based one`() {
		fun recorder(arm: DispatcherArm) =
			DefaultDispatcherRunRecorder(
				runId = "reply-stats",
				arm = arm,
				params =
					RunParameters(
						tickPeriodMs = 0L,
						historyN = 0,
						temperature = 0.0,
						maxActionsPerTick = 3,
						model = "m",
						seed = null
					)
			)

		val llm = recorder(DispatcherArm.LLM_TOOL_CALLING).snapshot().ollamaReplyStats

		assertThat(recorder(DispatcherArm.RULE_BASED).snapshot().ollamaReplyStats).isEqualTo(null)
		assertThat(llm?.replies).isEqualTo(0L)
		assertThat(llm?.evalCount).isEqualTo(null)
		assertThat(llm?.bySilentCycleCause?.keys).isEqualTo(
			SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).map { it.name }.toSet()
		)
	}

	/** Issue #1635 (schema version 42): the Ollama reply stats survive the JSON round trip. */
	@Test
	fun `serialization round-trips the Ollama reply stats`() {
		val stats =
			OllamaReplyStats(
				replies = 3L,
				evalCount = ReplyFigureDistribution(p50 = 12L, p95 = 2048L, max = 2048L),
				thinkingChars = ReplyFigureDistribution(p50 = 0L, p95 = 40L, max = 40L),
				contentChars = null,
				bySilentCycleCause = mapOf(SilentCycleCause.THINKING_TRUNCATED.name to ReplyFigureSums(1L, 2048L, 40L, 0L))
			)
		val snapshot = runSnapshot(arm = DispatcherArm.LLM_TOOL_CALLING).copy(ollamaReplyStats = stats)
		val json = Json { encodeDefaults = true }

		val read = json.decodeFromString(DispatcherRunSnapshot.serializer(), json.encodeToString(snapshot))

		assertThat(read.ollamaReplyStats).isEqualTo(stats)
	}

	/** Issue #1640 (schema version 38): the capacity per through route survives the JSON round trip. */
	@Test
	fun `serialization round-trips the capacity per through route`() {
		val used = linkedMapOf("N-Lib-2>S-Vrs-3" to ThroughRouteCapacityUseOutcome(1L, 1L))
		val snap =
			snapshotWith().copy(railwayOutcome = RailwayOutcome(throughRouteCapacityUsed = used))

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)

		assertThat(decoded.railwayOutcome.throughRouteCapacityUsed).isEqualTo(used)
	}

	/** Issue #1641 (schema version 37): the four traffic keys survive the JSON round trip. */
	@Test
	fun `serialization round-trips the traffic identity`() {
		val snap =
			snapshotWith().copy(
				trafficSeed = 1L,
				timetableRevision = 2,
				timetableLevel = "PEAK",
				disturbanceRange = "NORMAL"
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)

		assertThat(decoded.trafficSeed).isEqualTo(1L)
		assertThat(decoded.timetableRevision).isEqualTo(2)
		assertThat(decoded.timetableLevel).isEqualTo("PEAK")
		assertThat(decoded.disturbanceRange).isEqualTo("NORMAL")
	}

	/** Issue #1641: an older file has no traffic keys and decodes with all four absent. */
	@Test
	fun `a snapshot without the traffic keys decodes with them absent`() {
		val keys = setOf("trafficSeed", "timetableRevision", "timetableLevel", "disturbanceRange")
		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith().copy(trafficSeed = 4L))
		val withoutKeys = json.parseToJsonElement(encoded).jsonObject.filterKeys { it !in keys }

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), JsonObject(withoutKeys).toString())

		assertThat(decoded.trafficSeed).isNull()
		assertThat(decoded.timetableRevision).isNull()
		assertThat(decoded.timetableLevel).isNull()
		assertThat(decoded.disturbanceRange).isNull()
	}

	/** Issue #1792: the recorded traffic seed is the #1641 key, or the replay header's seed of an older file. */
	@Test
	fun `the recorded traffic seed is read wherever the file recorded it`() {
		val keyed = snapshotWith().copy(trafficSeed = 4L, commandStream = streamWithSeed(9L))
		val headerOnly = snapshotWith().copy(trafficSeed = null, commandStream = streamWithSeed(0L))
		val neither = snapshotWith().copy(trafficSeed = null, commandStream = null)

		assertThat(keyed.recordedTrafficSeed).isEqualTo(4L)
		assertThat(headerOnly.recordedTrafficSeed).isEqualTo(0L)
		assertThat(neither.recordedTrafficSeed).isNull()
	}

	/** Issue #1792: the derived seed is no run JSON key; this pins every top-level key a run JSON has. */
	@Test
	fun `the run JSON has exactly these top-level keys`() {
		val keys =
			"""
				schemaVersion runId arm params totalTicks ticksByOutcome timeoutNoOpByCause llmSuccessRate
				actionableTickRate noOpRate invalidOutputRate repairSuccessRate emittedByActionType rejectionsByCode
				applyFailuresByCode validAt1 correctAt1 oracleAgreementAt1 latencyP50Ms latencyP95Ms latencyMaxMs
				actionsByAuthor unattributedApplies terminalFallbackEngaged terminalFallbackTickIndex c7Clean
				completedNaturally endCause railwayOutcome loggedFatalSimExceptionCount
				loggedFatalSimExceptionFirstMessage circuitBreakerState circuitBreakerTotalSkips
				circuitBreakerOpenCount staleOriginRefusalsAfterSilentCycle skippedNextSectionOffers
				offeredNextSectionHops skippedNextSectionOffersStandingAtSignal longestSkippedOfferStreakCycles
				longestSkippedOfferStreakSimSeconds example processWallSeconds modelProfile generationCutCycles
				commandSource countedAutomatics silentCyclesByCause processFailure denialsByCode denialsByClass
				denialsByCodeAndDetail commitRefusalsByCode staleRefusals staleRefusalsByAuthor
				translationRefusalsByCode translationRefusalsByAuthor operatorRejected operatorApproved
				operatorExpired operatorApprovedStale operatorExpiredStale denials drainLagDnDistribution
				drainLagDoDistribution cyclesPartial cyclesRefused cyclesStale cyclesUndrained cyclesTimedOut
				emergencyLatencyBreaches commandStream trafficSeed timetableRevision timetableLevel disturbanceRange
				ollamaReplyStats dispatcherJoinTimeoutSeconds toolSurface toolNames maxLlmRenewalsInOneCycle
				actionLimitCyclesWithRenewal promptPartCuts pacingRateDistribution secondsAtMinimumSpeed
				capturedFatalSimExceptionCount capturedFatalSimExceptionFirstMessage queueDepthHighDistribution
				queueDepthLowDistribution queueOldestAgeMax cyclesFailedAfterEmissionByCause
				javaRuntimeVersion
			""".trim().split(Regex("\\s+"))
		val snapshot = snapshotWith()

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snapshot)

		assertThat(json.parseToJsonElement(encoded).jsonObject.keys).isEqualTo(keys.toSet())
	}

	/** Issue #1485 (schema version 20): both watchdog end causes survive the JSON round trip. */
	@Test
	fun `serialization round-trips the watchdog end causes`() {
		listOf(RunEndCause.ENGINE_STALLED, RunEndCause.DISPATCHER_IDLE).forEach { cause ->
			val snap = snapshotWith().copy(endCause = cause, completedNaturally = false)

			val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
			assertThat(encoded).contains("\"endCause\": \"${cause.name}\"")
			assertThat(json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded).endCause).isEqualTo(cause)
		}
	}

	/** Issue #1342: a version 14 file has no model profile and decodes with it absent. */
	@Test
	fun `a snapshot without a model profile key decodes with the profile absent`() {
		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith())
		val withoutKey = json.parseToJsonElement(encoded).jsonObject.filterKeys { it != "modelProfile" }

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), JsonObject(withoutKey).toString())

		assertThat(decoded.modelProfile).isNull()
	}

	/** The schema-55 files (Issue #1823 came later): the Java runtime version decodes absent. */
	@Test
	fun `a snapshot without the Java runtime version decodes with it absent`() {
		val encoded =
			json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith().copy(javaRuntimeVersion = "21.0.13.1+2"))
		val tree = json.parseToJsonElement(encoded).jsonObject
		assertThat(tree.getValue("javaRuntimeVersion").jsonPrimitive.content).isEqualTo("21.0.13.1+2")

		val schema55 =
			JsonObject(tree.filterKeys { it != "javaRuntimeVersion" } + ("schemaVersion" to JsonPrimitive(55))).toString()

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), schema55)
		assertThat(decoded.schemaVersion).isEqualTo(55)
		assertThat(decoded.javaRuntimeVersion).isNull()
	}

	/** The schema-54 files (#1729 F6 came later): the four operator-row counts decode absent, not zero. */
	@Test
	fun `a snapshot without the operator row counts decodes with them absent`() {
		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith())
		val withoutKeys =
			json.parseToJsonElement(encoded).jsonObject.filterKeys {
				it !in setOf("operatorApproved", "operatorExpired", "operatorApprovedStale", "operatorExpiredStale")
			}

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), JsonObject(withoutKeys).toString())

		assertThat(decoded.operatorApproved).isNull()
		assertThat(decoded.operatorExpired).isNull()
		assertThat(decoded.operatorApprovedStale).isNull()
		assertThat(decoded.operatorExpiredStale).isNull()
	}

	/**
	 * The owner ruling of 2026-11-27 on the review round (Issue #1342): a run records how many of
	 * its cycles a cut generation hit — the structured trace a run JSON needs once the emission seal
	 * makes a cut cycle that still acted (an earlier complete reply's command, classified by the
	 * emissions) look like a clean action tick. A counter, not a verdict.
	 */
	@Test
	fun `serialization round-trips the generation-cut counter`() {
		val snap = snapshotWith().copy(generationCutCycles = 2L)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"generationCutCycles\": 2")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.generationCutCycles).isEqualTo(2L)
	}

	/** A version 15 file has no generation-cut key; it decodes with the counter absent, not zero. */
	@Test
	fun `a snapshot without a generation-cut key decodes with the counter absent`() {
		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith())
		val withoutKey = json.parseToJsonElement(encoded).jsonObject.filterKeys { it != "generationCutCycles" }

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), JsonObject(withoutKey).toString())

		assertThat(decoded.generationCutCycles).isNull()
	}

	/** Issue #1302 (schema version 12): the skipped and offered NEXT SECTION counts survive the round-trip. */
	@Test
	fun `serialization round-trips the skipped NEXT SECTION offer counts`() {
		val snap =
			snapshotWith().copy(
				skippedNextSectionOffers = 3L,
				offeredNextSectionHops = 7L,
				skippedNextSectionOffersStandingAtSignal = 2L,
				longestSkippedOfferStreakCycles = 4L,
				longestSkippedOfferStreakSimSeconds = 12.5
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"skippedNextSectionOffers\": 3")
		assertThat(encoded).contains("\"offeredNextSectionHops\": 7")
		assertThat(encoded).contains("\"skippedNextSectionOffersStandingAtSignal\": 2")
		assertThat(encoded).contains("\"longestSkippedOfferStreakCycles\": 4")
		assertThat(encoded).contains("\"longestSkippedOfferStreakSimSeconds\": 12.5")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded).isEqualTo(snap)
	}

	/** Issue #1302: a run JSON written before schema 12 loads with both counts absent, never zero. */
	@Test
	fun `a version-8 fixture without the skipped-offer counts loads them as absent`() {
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), SCHEMA_V8_JSON)

		assertThat(decoded.skippedNextSectionOffers).isNull()
		assertThat(decoded.offeredNextSectionHops).isNull()
		assertThat(decoded.skippedNextSectionOffersStandingAtSignal).isNull()
		assertThat(decoded.longestSkippedOfferStreakCycles).isNull()
		assertThat(decoded.longestSkippedOfferStreakSimSeconds).isNull()
	}

	/** Issue #1306 (schema version 13): the performance row and the example survive encode→decode. */
	@Test
	fun `serialization round-trips the performance row and the example`() {
		val snap =
			snapshotWith(
				railwayOutcome =
					RailwayOutcome(
						wallSeconds = 1.25,
						simulationSeconds = 601.0,
						realTimeRatio = 480.8,
						routeSearchBudgetExceeded = 0L,
						reservePathCalls = 32L
					)
			).copy(example = ExampleNames.SHUNTING_LOOP, processWallSeconds = 1.8)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"reservePathCalls\": 32")
		assertThat(json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)).isEqualTo(snap)
	}

	/** Issue #1365 (schema version 11): the stale-origin refusal count survives the JSON round-trip. */
	@Test
	fun `serialization round-trips the stale-origin refusals after a silent cycle`() {
		val snap = snapshotWith().copy(staleOriginRefusalsAfterSilentCycle = 4L)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"staleOriginRefusalsAfterSilentCycle\": 4")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded).isEqualTo(snap)
	}

	/**
	 * Issue #676 (schema version 11) persists the run record next to the row figures. Every new
	 * figure has to survive encode→decode, the end classification included.
	 */
	@Test
	fun `serialization round-trips the run record figures`() {
		val snap =
			snapshotWith(
				railwayOutcome =
					RailwayOutcome(
						journeysCompleted = 17L,
						wrongExits = 10L,
						unfinishedJourneys = 2L,
						failedReservationsByKind = mapOf("ALL_PATHS_BLOCKED" to 142L),
						entryFailures = 0L,
						entryFailuresByKind = emptyMap(),
						stall = StallOutcome(listOf("T1", "T2"), listOf("T1", "T2"), persistedTicks = 3L, simTime = 99.5),
						expiredHoldingCount = 1L,
						expiredTailCount = 0L,
						staleReleaseCount = 0L,
						partialReleaseCount = 2L,
						capacityShownToDispatcher = 4L,
						topologyCapacity = 4L,
						endTime = 600.0,
						endTimeReached = true,
						endClassification = RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS
					)
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"endClassification\": \"CUTOFF_WITH_UNFINISHED_JOURNEYS\"")
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)

		assertThat(decoded).isEqualTo(snap)
	}

	/**
	 * Issue #1365: a run JSON written before the field existed still loads, with the count absent
	 * (not measured), never zero.
	 */
	@Test
	fun `a version-8 fixture without the stale-origin count loads it as absent`() {
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), SCHEMA_V8_JSON)

		assertThat(decoded.staleOriginRefusalsAfterSilentCycle).isNull()
	}

	/**
	 * A version-10 file has none of the run-record keys. It must still load, with every record
	 * figure absent -- not zero -- and its row figures kept as stored.
	 */
	@Test
	fun `a version-10 file without the run-record figures loads with them absent`() {
		val current =
			json
				.parseToJsonElement(
					json.encodeToString(
						DispatcherRunSnapshot.serializer(),
						snapshotWith(railwayOutcome = RailwayOutcome(journeysCompleted = 15L, unresolvedAtRunEnd = 0L))
					)
				).jsonObject
		val recordKeys =
			setOf(
				"wrongExits",
				"unfinishedJourneys",
				"failedReservationsByKind",
				"entryFailures",
				"entryFailuresByKind",
				"stall",
				"expiredHoldingCount",
				"expiredTailCount",
				"staleReleaseCount",
				"partialReleaseCount",
				"capacityShownToDispatcher",
				"topologyCapacity",
				"endTime",
				"endTimeReached",
				"endClassification"
			)
		val legacyOutcome = JsonObject(current.getValue("railwayOutcome").jsonObject - recordKeys)
		val legacy =
			JsonObject(
				current +
					("schemaVersion" to JsonPrimitive(SCHEMA_VERSION_WITH_UNRESOLVED_AT_RUN_END)) +
					("railwayOutcome" to legacyOutcome)
			)

		val decoded = json.decodeFromJsonElement(DispatcherRunSnapshot.serializer(), legacy)

		assertThat(decoded.schemaVersion).isEqualTo(SCHEMA_VERSION_WITH_UNRESOLVED_AT_RUN_END)
		assertThat(decoded.railwayOutcome)
			.isEqualTo(RailwayOutcome(journeysCompleted = 15L, unresolvedAtRunEnd = 0L))
		assertThat(decoded.railwayOutcome.endClassification).isNull()
		assertThat(decoded.railwayOutcome.wrongExits).isNull()
	}

	/**
	 * Issue #988 (schema version 9). `ticksByOutcome` is keyed by enum name, so a version-8 file
	 * (written before [TickOutcome.LLM_SILENT_ALL_MOVING] existed) still decodes unchanged.
	 */
	@Test
	fun `a version-8 fixture without the all-moving key still loads`() {
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), SCHEMA_V8_JSON)

		assertThat(decoded.schemaVersion).isEqualTo(SCHEMA_VERSION_WITH_CIRCUIT_BREAKER_STATS)
		assertThat(decoded.ticksByOutcomeTyped()[TickOutcome.LLM_SILENT_ALL_MOVING]).isNull()
		assertThat(decoded.llmSuccessRate).isEqualTo(0.75)
	}

	@Test
	fun `serialization round-trips a non-zero LLM_SILENT_ALL_MOVING count`() {
		val snap =
			snapshotWith(
				ticksByOutcome = mapOf(TickOutcome.LLM_SILENT_ALL_MOVING.name to 3L),
				totalTicks = 3L
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)

		assertThat(decoded.ticksByOutcomeTyped()[TickOutcome.LLM_SILENT_ALL_MOVING]).isEqualTo(3L)
	}

	/**
	 * [DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_ACTIONABLE_TICK_RATE] is deliberately
	 * pinned to 6 rather than tracking [DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION], so that an
	 * unrelated bump does not re-flag version-6 files as carrying a defaulted rate. Issue #930's
	 * bump to 7 is exactly such an unrelated bump, so this pins the two apart.
	 */
	@Test
	fun `the actionable-rate introduction version does not follow the current schema version`() {
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_ACTIONABLE_TICK_RATE)
			.isEqualTo(SCHEMA_VERSION_WITH_ACTIONABLE_RATE)
	}

	@Test
	fun `a snapshot defaults to the current schema version, an unmeasured railway outcome, and no fatal-exception scan`() {
		val snap = snapshotWith()
		assertThat(snap.schemaVersion).isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
		assertThat(snap.railwayOutcome).isEqualTo(RailwayOutcome.UNMEASURED)
		assertThat(snap.railwayOutcome.journeysCompleted).isNull()
		assertThat(snap.loggedFatalSimExceptionCount).isNull()
		assertThat(snap.loggedFatalSimExceptionFirstMessage).isNull()
	}

	// ── Fatal-exception fields (measurement-integrity fix for #834's C2 condition, renamed #913) ──

	@Test
	fun `serialization round-trips a snapshot carrying a measured logged-fatal-sim-exception count of zero`() {
		val snap = snapshotWith(loggedFatalSimExceptionCount = 0L, loggedFatalSimExceptionFirstMessage = null)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"loggedFatalSimExceptionCount\": 0")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.loggedFatalSimExceptionCount).isEqualTo(0L)
		assertThat(decoded.loggedFatalSimExceptionFirstMessage).isNull()
	}

	@Test
	fun `serialization round-trips a snapshot carrying a nonzero logged-fatal-sim-exception finding`() {
		val snap =
			snapshotWith(
				loggedFatalSimExceptionCount = 3L,
				loggedFatalSimExceptionFirstMessage = "SimulationException[FATAL]: pathToSemaphore null at time 12.5"
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)

		assertThat(decoded).isEqualTo(snap)
		assertThat(decoded.loggedFatalSimExceptionCount).isEqualTo(3L)
		assertThat(decoded.loggedFatalSimExceptionFirstMessage)
			.isEqualTo("SimulationException[FATAL]: pathToSemaphore null at time 12.5")
	}

	/**
	 * Absent must survive the JSON round-trip as absent, exactly like [RailwayOutcome]'s own
	 * absent-vs-zero guarantee. Were `loggedFatalSimExceptionCount` encoded as `0` for a run
	 * whose log was never scanned, a sweep would rank that run as measured-clean rather than
	 * not-measured.
	 */
	@Test
	fun `serialization round-trips an absent logged-fatal-sim-exception scan as JSON null, never as zero`() {
		val snap = snapshotWith(loggedFatalSimExceptionCount = null, loggedFatalSimExceptionFirstMessage = null)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"loggedFatalSimExceptionCount\": null")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.loggedFatalSimExceptionCount).isNull()
	}

	// ── Queue depths (Issue #1624) ──

	@Test
	fun `a snapshot defaults to no queue depths, written as JSON null`() {
		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snapshotWith())

		assertThat(encoded).contains("\"queueDepthHighDistribution\": null")
		assertThat(encoded).contains("\"queueDepthLowDistribution\": null")
		assertThat(encoded).contains("\"queueOldestAgeMax\": null")
	}

	@Test
	fun `serialization round-trips the queue depths of a routed run`() {
		val snap =
			snapshotWith().copy(
				queueDepthHighDistribution = linkedMapOf("0" to 40L, "2" to 3L),
				queueDepthLowDistribution = linkedMapOf("0" to 42L, "1" to 1L),
				queueOldestAgeMax = 2L
			)

		val decoded =
			json.decodeFromString(
				DispatcherRunSnapshot.serializer(),
				json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
			)

		assertThat(decoded).isEqualTo(snap)
	}

	// ── In-run FATAL capture (Issue #1625) ──

	@Test
	fun `a snapshot defaults to no in-run FATAL capture, written as JSON null and never as zero`() {
		val snap = snapshotWith()

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"capturedFatalSimExceptionCount\": null")
		assertThat(encoded).contains("\"capturedFatalSimExceptionFirstMessage\": null")
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.capturedFatalSimExceptionCount).isNull()
	}

	@Test
	fun `serialization round-trips an in-run FATAL capture next to a different log scan`() {
		val snap =
			snapshotWith(loggedFatalSimExceptionCount = 0L).copy(
				capturedFatalSimExceptionCount = 2L,
				capturedFatalSimExceptionFirstMessage = "SimulationException[FATAL]: Fault injected at time 5.0"
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"capturedFatalSimExceptionCount\": 2")
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded).isEqualTo(snap)
		assertThat(decoded.loggedFatalSimExceptionCount, name = "log scan").isEqualTo(0L)
	}

	@Test
	fun `serialization round-trips a snapshot carrying measured railway outcomes`() {
		val snap =
			snapshotWith(
				railwayOutcome =
					RailwayOutcome(
						journeysCompleted = 5L,
						trainsEntered = 13L,
						trainsExited = 12L,
						maxConcurrentTrains = 2L,
						blockTransitions = 173L,
						conflicts = 1L,
						failedReservations = 8L,
						unresolvedAtRunEnd = 2L
					)
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)

		assertThat(decoded).isEqualTo(snap)
		assertThat(decoded.schemaVersion).isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
		assertThat(decoded.railwayOutcome.blockTransitions).isEqualTo(173L)
		assertThat(decoded.railwayOutcome.unresolvedAtRunEnd).isEqualTo(2L)
	}

	/**
	 * Issue #1280 (schema version 10) added [RailwayOutcome.unresolvedAtRunEnd] with a `null`
	 * default. A file written before it has no such key and must still load, with the figure
	 * absent — not zero — and its `conflicts` (which then still included the end-of-run flush)
	 * kept as stored.
	 */
	@Test
	fun `a pre-1280 file without unresolvedAtRunEnd loads with the figure absent`() {
		val current =
			json
				.parseToJsonElement(
					json.encodeToString(
						DispatcherRunSnapshot.serializer(),
						snapshotWith(railwayOutcome = RailwayOutcome(conflicts = 2L, unresolvedAtRunEnd = 5L))
					)
				).jsonObject
		val legacyOutcome = JsonObject(current.getValue("railwayOutcome").jsonObject - "unresolvedAtRunEnd")
		val legacy =
			JsonObject(
				current +
					("schemaVersion" to JsonPrimitive(SCHEMA_VERSION_WITH_ALL_MOVING_OUTCOME)) +
					("railwayOutcome" to legacyOutcome)
			)

		val decoded = json.decodeFromJsonElement(DispatcherRunSnapshot.serializer(), legacy)

		assertThat(decoded.schemaVersion).isEqualTo(SCHEMA_VERSION_WITH_ALL_MOVING_OUTCOME)
		assertThat(decoded.railwayOutcome.conflicts).isEqualTo(2L)
		assertThat(decoded.railwayOutcome.unresolvedAtRunEnd).isNull()
	}

	@Test
	fun `serialization round-trips circuit breaker end-of-run measurements`() {
		val snap =
			snapshotWith().copy(
				circuitBreakerState = LlmCircuitBreaker.State.OPEN,
				circuitBreakerTotalSkips = 12L,
				circuitBreakerOpenCount = 3L
			)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"circuitBreakerState\": \"OPEN\"")
		assertThat(encoded).contains("\"circuitBreakerTotalSkips\": 12")
		assertThat(encoded).contains("\"circuitBreakerOpenCount\": 3")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded).isEqualTo(snap)
	}

	/**
	 * Absent must survive the JSON round-trip as absent. Were `railwayOutcome` encoded with `0`
	 * placeholders, a sweep would rank a rule-based arm and an unmeasured arm identically.
	 */
	@Test
	fun `serialization round-trips absent railway outcomes as JSON null, never as zero`() {
		val snap = snapshotWith(railwayOutcome = RailwayOutcome.UNMEASURED)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"journeysCompleted\": null")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.railwayOutcome.journeysCompleted).isNull()
		assertThat(decoded.railwayOutcome.trainsEntered).isNull()
	}

	// ── actionableTickRate / schema version 6 (Issue #927) ────────────────────

	@Test
	fun `schema version 6 round-trips actionableTickRate`() {
		val snap = snapshotWith().copy(actionableTickRate = 0.6)

		val encoded = json.encodeToString(DispatcherRunSnapshot.serializer(), snap)
		assertThat(encoded).contains("\"actionableTickRate\": 0.6")

		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), encoded)
		assertThat(decoded.actionableTickRate).isEqualTo(0.6)
		assertThat(decoded.schemaVersion).isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
	}

	/**
	 * A literal schema-version-5 document — exactly as written before Issue #927 added
	 * [DispatcherRunSnapshot.actionableTickRate] — must still decode. Written out in full rather
	 * than derived from the current serializer, for the same reason as the version-1/version-3
	 * fixtures pinned in `DefaultRunSnapshotStoreTest`: a derived fixture would silently track
	 * every future schema change and stop testing backward compatibility at all.
	 *
	 * Per [DispatcherRunSnapshot.actionableTickRate]'s own KDoc, the field defaults to
	 * [DispatcherRunSnapshot.llmSuccessRate] when absent from the JSON — the correct value for
	 * this data, since a pre-#927 run's `ticksByOutcome` cannot contain
	 * [TickOutcome.LLM_SILENT_NONACTIONABLE].
	 */
	@Test
	fun `a version-5 fixture still loads with actionableTickRate defaulted to llmSuccessRate`() {
		val decoded = json.decodeFromString(DispatcherRunSnapshot.serializer(), SCHEMA_V5_JSON)

		assertThat(decoded.schemaVersion).isEqualTo(5)
		assertThat(decoded.llmSuccessRate).isEqualTo(0.75)
		assertThat(decoded.actionableTickRate).isEqualTo(0.75)
		assertThat(decoded.circuitBreakerState).isNull()
		assertThat(decoded.circuitBreakerTotalSkips).isNull()
		assertThat(decoded.circuitBreakerOpenCount).isNull()
	}

	private companion object {
		/** Pinned literally so a future bump has to touch this test deliberately. */
		private const val SCHEMA_VERSION_WITH_ACTIONABLE_RATE: Int = 6

		/** Issue #1074 added circuit-breaker end-of-run measurements. */
		private const val SCHEMA_VERSION_WITH_CIRCUIT_BREAKER_STATS: Int = 8

		/** Issue #988 added the [TickOutcome.LLM_SILENT_ALL_MOVING] tick outcome. */
		private const val SCHEMA_VERSION_WITH_ALL_MOVING_OUTCOME: Int = 9

		/** Issue #1280 split the contentions still open at run end out of the conflict count. */
		private const val SCHEMA_VERSION_WITH_UNRESOLVED_AT_RUN_END: Int = 10

		/** Issue #1476 added the clean-run rule counters (Issue #1306 had added the performance row, 13; #1514 had reached 16). */
		private const val SCHEMA_VERSION_WITH_CLEAN_RUN_RULE: Int = 17
		private const val SCHEMA_VERSION_WITH_PROCESS_FAILURE: Int = 18
		private const val SCHEMA_VERSION_WITH_TYPED_DENIALS: Int = 19

		/** Issue #1306 added the performance row. */
		private const val SCHEMA_VERSION_WITH_PERFORMANCE_ROW: Int = 13

		/** Issue #1457 added the refused entries at run end. */
		private const val SCHEMA_VERSION_WITH_REFUSED_ENTRIES: Int = 14

		/** Issue #1342 added the model profile and the THINKING_TRUNCATED cause key. */
		private const val SCHEMA_VERSION_WITH_MODEL_PROFILE: Int = 15

		/** The owner ruling on #1342's review round added the generation-cut counter. */
		private const val SCHEMA_VERSION_WITH_GENERATION_CUT: Int = 16

		/** The version the planned stops of #1590 reached, one below the record's declared keys (#1587). */
		private const val SCHEMA_VERSION_WITH_PLANNED_STOPS: Int = 25

		/** The keys schema 26 (Issue #1587) added to the model profile record; a version 25 record has none of them. */
		private val DECLARED_PROFILE_KEYS: Set<String> =
			setOf(
				"profileId",
				"think",
				"numCtx",
				"toolMode",
				"maxAgentIterations",
				"expectedP95CycleLatencySeconds",
				"idleBoundSimSeconds",
				"warningLeadTimeSimSeconds",
				"profileMatch",
				"profileOverrides"
			)

		private val json =
			Json {
				prettyPrint = true
				encodeDefaults = true
			}

		/**
		 * A literal schema-version-5 run document, exactly as `DefaultRunSnapshotStore` wrote it
		 * before Issue #927 added `actionableTickRate`. No `actionableTickRate` key is present.
		 */
		private val SCHEMA_V5_JSON =
			"""
			{
				"schemaVersion": 5,
				"runId": "legacy-v5-001",
				"arm": "RULE_BASED",
				"params": {
					"tickPeriodMs": 500,
					"historyN": 10,
					"temperature": 0.0,
					"maxActionsPerTick": 3,
					"model": "",
					"seed": null
				},
				"totalTicks": 4,
				"ticksByOutcome": { "LLM_ACTIONS": 3, "RULE_FALLBACK": 1 },
				"timeoutNoOpByCause": { "DEADLINE_MISS": 0 },
				"llmSuccessRate": 0.75,
				"noOpRate": 0.0,
				"invalidOutputRate": 0.0,
				"repairSuccessRate": 0.0,
				"emittedByActionType": {},
				"rejectionsByCode": {},
				"applyFailuresByCode": {},
				"validAt1": 0.0,
				"correctAt1": null,
				"oracleAgreementAt1": null,
				"latencyP50Ms": 100,
				"latencyP95Ms": 200,
				"latencyMaxMs": 300,
				"actionsByAuthor": {},
				"unattributedApplies": 0,
				"terminalFallbackEngaged": false,
				"terminalFallbackTickIndex": null,
				"c7Clean": true,
				"completedNaturally": true,
				"endCause": "NATURAL_COMPLETION"
			}
			""".trimIndent()

		/** A literal schema-version-8 document: has `actionableTickRate` and circuit-breaker stats. */
		private val SCHEMA_V8_JSON =
			"""
			{
				"schemaVersion": 8,
				"runId": "legacy-v8-001",
				"arm": "RULE_BASED",
				"params": {
					"tickPeriodMs": 500,
					"historyN": 10,
					"temperature": 0.0,
					"maxActionsPerTick": 3,
					"model": "",
					"seed": null
				},
				"totalTicks": 4,
				"ticksByOutcome": { "LLM_ACTIONS": 3, "RULE_FALLBACK": 1 },
				"timeoutNoOpByCause": { "DEADLINE_MISS": 0 },
				"llmSuccessRate": 0.75,
				"actionableTickRate": 0.75,
				"noOpRate": 0.0,
				"invalidOutputRate": 0.0,
				"repairSuccessRate": 0.0,
				"emittedByActionType": {},
				"rejectionsByCode": {},
				"applyFailuresByCode": {},
				"validAt1": 0.0,
				"correctAt1": null,
				"oracleAgreementAt1": null,
				"latencyP50Ms": 100,
				"latencyP95Ms": 200,
				"latencyMaxMs": 300,
				"actionsByAuthor": {},
				"unattributedApplies": 0,
				"terminalFallbackEngaged": false,
				"terminalFallbackTickIndex": null,
				"c7Clean": true,
				"completedNaturally": true,
				"endCause": "NATURAL_COMPLETION",
				"circuitBreakerState": "CLOSED",
				"circuitBreakerTotalSkips": 0,
				"circuitBreakerOpenCount": 0
			}
			""".trimIndent()
	}
}
