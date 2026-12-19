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

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Unit tests for [DefaultRunSnapshotStore].
 *
 * Verifies:
 * - JSON round-trip: `write` → `readAll` → equal snapshot
 * - Schema versioning: snapshots with a higher schemaVersion are silently skipped
 * - Corrupt/malformed JSON files are silently skipped without throwing
 * - Multiple snapshots from different arms land in the correct sub-directories
 * - Backward compatibility: a schema-version-1 file (written before SP2c.11 added
 *   `railwayOutcome`) is still read, with its railway figures absent rather than zero
 *
 * @since Issue #845 (SP2c.22 — run identity and per-run JSON persistence)
 */
class DefaultRunSnapshotStoreTest {
	@Test
	fun `write and readAll round-trips a snapshot with equality`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val snapshot = runSnapshot(runId = "round-trip-001", arm = DispatcherArm.RULE_BASED)

		store.write(snapshot)

		val read = store.readAll(tmpDir)
		assertThat(read).hasSize(1)
		assertThat(read.first()).isEqualTo(snapshot)
	}

	@Test
	fun `write creates a JSON file under arm sub-directory`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val snapshot = runSnapshot(runId = "dir-test-001", arm = DispatcherArm.LLM_TOOL_CALLING)

		val written = store.write(snapshot)

		assertThat(Files.exists(written)).isTrue()
		// File must be under <root>/llm_tool_calling/
		val expected = tmpDir.resolve("llm_tool_calling")
		assertThat(written.parent).isEqualTo(expected)
	}

	@Test
	fun `readAll returns empty list when root does not exist`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir.resolve("nonexistent"))
		assertThat(store.readAll(tmpDir.resolve("nonexistent"))).hasSize(0)
	}

	@Test
	fun `readAll skips a future-schema-version file without throwing`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		// Write a snapshot with the current version first (this will be read successfully)
		val goodSnap = runSnapshot(runId = "good-001")
		store.write(goodSnap)

		// Manually write a file with a future schemaVersion
		val futureJson = buildFutureSchemaJson(runId = "future-001")
		val futureDir = tmpDir.resolve("rule_based")
		Files.createDirectories(futureDir)
		Files.writeString(futureDir.resolve("future.json"), futureJson)

		// readAll should return only the good snapshot; the future one is silently skipped
		val results = store.readAll(tmpDir)
		assertThat(results).hasSize(1)
		assertThat(results.first().runId).isEqualTo("good-001")
	}

	@Test
	fun `readAll skips a corrupt JSON file without throwing`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		// Write a snapshot with valid JSON first (this will be read successfully)
		val goodSnap = runSnapshot(runId = "good-002")
		store.write(goodSnap)

		// Manually write a file containing malformed JSON (not parseable at all)
		val corruptDir = tmpDir.resolve("rule_based")
		Files.createDirectories(corruptDir)
		Files.writeString(corruptDir.resolve("corrupt.json"), "{ this is not valid JSON ][")

		// readAll must not throw and must return only the good snapshot
		val results = store.readAll(tmpDir)
		assertThat(results).hasSize(1)
		assertThat(results.first().runId).isEqualTo("good-002")
	}

	@Test
	fun `readAll handles multiple snapshots from different arms`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		store.write(runSnapshot(runId = "a001", arm = DispatcherArm.RULE_BASED))
		store.write(runSnapshot(runId = "b001", arm = DispatcherArm.LLM_TOOL_CALLING))
		store.write(runSnapshot(runId = "c001", arm = DispatcherArm.LLM_CONSTRAINED_JSON))

		val results = store.readAll(tmpDir)
		assertThat(results).hasSize(3)
	}

	@Test
	fun `round-trip preserves totalTicks and ticksByOutcome invariant`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val snapshot = runSnapshot(runId = "inv-test-001", ruleFallbackTicks = 4L)

		store.write(snapshot)
		val read = store.readAll(tmpDir).first()

		assertThat(read.ticksByOutcome.values.sum()).isEqualTo(read.totalTicks)
	}

	/**
	 * Schema-version-1 compatibility (Issue #834, SP2c.11).
	 *
	 * v1 predates the `railwayOutcome` field. Because that field carries a default
	 * ([RailwayOutcome.UNMEASURED]), kotlinx.serialization fills it in and a v1 file stays
	 * readable — which is the whole compatibility decision, so it is pinned here against a
	 * literal v1 document rather than against anything the current code can produce.
	 *
	 * The v1 run's railway figures come back **absent**, not zero: nothing measured them, and a
	 * zero would let an old run be ranked alongside a genuinely-idle new one.
	 *
	 * The `params` object in [SCHEMA_V1_JSON] also predates [RunParameters.inferenceTimeoutSeconds]
	 * and [RunParameters.promptVariant] (added in this same #834/SP2c.11 wave) — this is the
	 * pinning test for the hazard documented on [RunParameters] itself: because both fields carry
	 * defaults, this literal pre-#834 document still decodes instead of being silently dropped by
	 * [DefaultRunSnapshotStore.readAll]'s WARN-and-skip catch-all.
	 */
	@Test
	fun `readAll still reads a schema-version-1 file and reports its railway figures as absent`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val armDir = tmpDir.resolve("rule_based")
		Files.createDirectories(armDir)
		Files.writeString(armDir.resolve("legacy-v1.json"), SCHEMA_V1_JSON)

		val results = store.readAll(tmpDir)

		assertThat(results).hasSize(1)
		val legacy = results.first()
		assertThat(legacy.runId).isEqualTo("legacy-v1-001")
		// The file's own version is preserved, not rewritten to the current one.
		assertThat(legacy.schemaVersion).isEqualTo(1)
		assertThat(legacy.totalTicks).isEqualTo(3L)
		assertThat(legacy.railwayOutcome).isEqualTo(RailwayOutcome.UNMEASURED)
		assertThat(legacy.railwayOutcome.trainsEntered).isNull()
		assertThat(legacy.railwayOutcome.blockTransitions).isNull()
		// #834/SP2c.11: params.inferenceTimeoutSeconds/promptVariant are absent from the literal
		// JSON above and must decode to their defaults, not fail the whole file.
		assertThat(legacy.params.inferenceTimeoutSeconds).isEqualTo(RunParameters.LEGACY_INFERENCE_TIMEOUT_SECONDS)
		assertThat(legacy.params.promptVariant).isEqualTo(RunParameters.DEFAULT_PROMPT_VARIANT)
		// Review finding #3 (Issue #834): the latency fields widened from Long to Long?; a v1 file
		// that stored concrete values must still decode them (not collapse to null), and a stored 0
		// would decode to Long?(0) — absent is not zero now works both directions.
		assertThat(legacy.latencyP50Ms).isEqualTo(100L)
		assertThat(legacy.latencyP95Ms).isEqualTo(200L)
		assertThat(legacy.latencyMaxMs).isEqualTo(300L)
	}

	/**
	 * A run record written before [cz.vutbr.fit.interlockSim.dispatcher.RejectionCode.TARGET_NOT_NEXT_SECTION]
	 * existed (Issue #1378) carries no key for it. It must still load, and the aggregator must zero-fill
	 * the new code rather than drop the run or fail the report — the same holds for any code added later.
	 */
	@Test
	fun `a record without the TARGET_NOT_NEXT_SECTION key loads and aggregates the code as zero`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val armDir = tmpDir.resolve("llm_tool_calling")
		Files.createDirectories(armDir)
		val preIssue1378 =
			SCHEMA_V1_JSON.replaceFirst(
				"\"rejectionsByCode\": {}",
				"\"rejectionsByCode\": {\"TARGET_NOT_TRAIN_DESTINATION\": 4}"
			)
		check(preIssue1378 != SCHEMA_V1_JSON) { "fixture edit did not apply" }
		Files.writeString(armDir.resolve("pre-1378.json"), preIssue1378)

		val results = store.readAll(tmpDir)

		assertThat(results).hasSize(1)
		val typed = results.first().rejectionsByCodeTyped()
		assertThat(typed[RejectionCode.TARGET_NOT_TRAIN_DESTINATION]).isEqualTo(4L)
		val report = RunReportAggregator(store).aggregate(results)
		assertThat(report.rejectionCounts[RejectionCode.TARGET_NOT_NEXT_SECTION.denialCode]).isEqualTo(0L)
		assertThat(report.rejectionCounts[RejectionCode.TARGET_NOT_TRAIN_DESTINATION.denialCode]).isEqualTo(4L)
	}

	/**
	 * Schema-version-3 backward compatibility for the `endCause` enum (Issue #909, SP2c).
	 *
	 * v4 added [RunEndCause.TERMINATED_EARLY] but kept [RunEndCause.TIMEOUT_ABORT]; existing persisted
	 * v3 run JSONs that stored `"endCause": "TIMEOUT_ABORT"` (every headless run killed by the sweep
	 * driver's wall-clock watchdog, before #909 split that case off from a genuine deadlock) must
	 * still decode. That guarantee is documented on [DispatcherRunSnapshot] but was not pinned by a
	 * test, so this pins it against a **literal** v3 document — not a round-trip, which would silently
	 * track any future enum change and stop testing backward compatibility at all.
	 *
	 * The decoded run comes back with `endCause = TIMEOUT_ABORT`, `completedNaturally = false`, and
	 * its own `schemaVersion = 3` (preserved, not rewritten to the current one). The aggregator's
	 * [RunReportAggregator.runPassed] predicate must treat it as non-passing: a wall-clock kill is
	 * not a clean completion, and a single passing-rated TIMEOUT_ABORT would let a hung arm sail
	 * through the A4 gate.
	 *
	 * This is a literal-JSON test, not a round-trip: were `TIMEOUT_ABORT` removed from [RunEndCause],
	 * the direct `decodeFromString` below would throw `SerializationException` and the test would fail
	 * loudly, instead of the store's `readAll` silently WARN-and-skipping the file and masking the
	 * regression as an empty result.
	 */
	@Test
	fun `readAll still decodes a literal schema-version-3 TIMEOUT_ABORT run and the aggregator counts it non-passing`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val armDir = tmpDir.resolve("rule_based")
		Files.createDirectories(armDir)
		Files.writeString(armDir.resolve("legacy-v3-timeout-abort.json"), SCHEMA_V3_TIMEOUT_ABORT_JSON)

		// 1. The store's WARN-and-skip readAll path must still read it (not skip it).
		val results = store.readAll(tmpDir)
		assertThat(results).hasSize(1)
		val legacy = results.first()
		assertThat(legacy.runId).isEqualTo("legacy-v3-timeout-abort-001")
		// The file's own version is preserved, not rewritten to the current one.
		assertThat(legacy.schemaVersion).isEqualTo(3)
		assertThat(legacy.endCause).isEqualTo(RunEndCause.TIMEOUT_ABORT)
		assertThat(legacy.completedNaturally).isEqualTo(false)
		// v3-era `fatalExceptionCount` is stored in the literal JSON, but after the v5 field
		// rename it is decoded under the new name `loggedFatalSimExceptionCount`. Because the JSON
		// key no longer matches, kotlinx.serialization supplies the default (null). Old files
		// written with `fatalExceptionCount` are therefore treated as "not scanned" — the honest
		// value for a run whose log was measured under a now-superseded field name.
		assertThat(legacy.loggedFatalSimExceptionCount).isNull()
		assertThat(legacy.loggedFatalSimExceptionFirstMessage).isNull()

		// 2. Direct decode of the literal JSON so the failure is a thrown exception, not a silent
		//    skip, if TIMEOUT_ABORT is ever removed from the enum.
		val direct = SCHEMA_V3_JSON.decodeFromString(DispatcherRunSnapshot.serializer(), SCHEMA_V3_TIMEOUT_ABORT_JSON)
		assertThat(direct.endCause).isEqualTo(RunEndCause.TIMEOUT_ABORT)
		assertThat(direct.completedNaturally).isEqualTo(false)
		assertThat(direct.schemaVersion).isEqualTo(3)

		// 3. The aggregator's per-run gate predicate must treat this run as non-passing.
		val aggregator = RunReportAggregator(store)
		assertThat(aggregator.runPassed(legacy)).isFalse()
	}

	/**
	 * Issue #676 bumped the schema to 11 with the run-record figures. A version-10 file on disk, which
	 * has none of their keys, is still read, with its row figures kept and the record figures absent.
	 */
	@Test
	fun `readAll still reads a schema-version-10 file and reports its run-record figures as absent`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val row = RailwayOutcome(journeysCompleted = 15L, trainsEntered = 15L, trainsExited = 15L, unresolvedAtRunEnd = 0L)
		val current =
			FUTURE_SCHEMA_JSON_CODEC
				.parseToJsonElement(
					FUTURE_SCHEMA_JSON_CODEC.encodeToString(
						DispatcherRunSnapshot.serializer(),
						runSnapshot(runId = "legacy-v10-001").copy(railwayOutcome = row)
					)
				).jsonObject
		val rowKeys =
			setOf(
				"journeysCompleted",
				"trainsEntered",
				"trainsExited",
				"maxConcurrentTrains",
				"blockTransitions",
				"conflicts",
				"failedReservations",
				"unresolvedAtRunEnd"
			)
		val v10Outcome = JsonObject(current.getValue("railwayOutcome").jsonObject.filterKeys { it in rowKeys })
		val v10 = JsonObject(current + ("schemaVersion" to JsonPrimitive(10)) + ("railwayOutcome" to v10Outcome))
		val armDir = tmpDir.resolve("rule_based")
		Files.createDirectories(armDir)
		Files.writeString(armDir.resolve("legacy-v10.json"), v10.toString())

		val legacy = store.readAll(tmpDir).single()

		assertThat(legacy.schemaVersion).isEqualTo(10)
		assertThat(legacy.railwayOutcome).isEqualTo(row)
		assertThat(legacy.railwayOutcome.endClassification).isNull()
	}

	/**
	 * A schema-version-11 run (Issue #1306): written before the performance row and the example
	 * existed, so it has none of their keys, and is still read with them absent.
	 */
	@Test
	fun `readAll still reads a schema-version-11 file and reports its performance row as absent`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val v11Outcome = RailwayOutcome(journeysCompleted = 15L, trainsExited = 15L, endTime = 601.0)
		val current =
			FUTURE_SCHEMA_JSON_CODEC
				.parseToJsonElement(
					FUTURE_SCHEMA_JSON_CODEC.encodeToString(
						DispatcherRunSnapshot.serializer(),
						runSnapshot(runId = "legacy-v11-001").copy(railwayOutcome = v11Outcome)
					)
				).jsonObject
		val v12Keys =
			setOf("wallSeconds", "simulationSeconds", "realTimeRatio", "routeSearchBudgetExceeded", "reservePathCalls")
		val outcome = JsonObject(current.getValue("railwayOutcome").jsonObject.filterKeys { it !in v12Keys })
		val v11 =
			JsonObject(
				current.filterKeys { it != "example" } + ("schemaVersion" to JsonPrimitive(11)) + ("railwayOutcome" to outcome)
			)
		val armDir = tmpDir.resolve("rule_based")
		Files.createDirectories(armDir)
		Files.writeString(armDir.resolve("legacy-v11.json"), v11.toString())

		val legacy = store.readAll(tmpDir).single()

		assertThat(legacy.schemaVersion).isEqualTo(11)
		assertThat(legacy.railwayOutcome).isEqualTo(v11Outcome)
		assertThat(legacy.railwayOutcome.wallSeconds).isNull()
		assertThat(legacy.example).isNull()
	}

	/**
	 * A literal schema-version-10 vyhybna document (Issue #676 fix round 1): the shape of a run JSON
	 * written on 2026-10-31 by the version-10 code (maps trimmed to a few keys), with the per-run
	 * railway figures of a vyhybna `shuntingLoop` control-arm run at 600 s on that code (15 exits; it
	 * is not an #895 file — the #895 control arm exited 11). Not built from the current encoder, so it
	 * keeps testing the old shape when the encoder changes.
	 */
	@Test
	fun `readAll still decodes a literal schema-version-10 control-arm run`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val armDir = tmpDir.resolve("rule_based")
		Files.createDirectories(armDir)
		Files.writeString(armDir.resolve("legacy-v10-literal.json"), SCHEMA_V10_JSON)

		val legacy = store.readAll(tmpDir).single()

		assertThat(legacy.schemaVersion).isEqualTo(10)
		assertThat(legacy.endCause).isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(legacy.railwayOutcome).isEqualTo(
			RailwayOutcome(
				journeysCompleted = 15L,
				trainsEntered = 15L,
				trainsExited = 15L,
				maxConcurrentTrains = 2L,
				blockTransitions = 30L,
				conflicts = 0L,
				failedReservations = 2L,
				unresolvedAtRunEnd = 0L
			)
		)
		assertThat(legacy.railwayOutcome.endClassification).isNull()
		assertThat(legacy.railwayOutcome.wrongExits).isNull()
		// Issue #1315: a file without an example keeps the vyhybna bar of #895, so its verdict does not move.
		assertThat(ExitPassBars.barFor(legacy.example)).isEqualTo(RunReportAggregator.MIN_TRAINS_EXITED)
		assertThat(RunReportAggregator(store).runPassed(legacy), "runPassed").isTrue()
	}

	/**
	 * The exit bar on the old file shape (Issue #1315): a schema-version-10 vyhybna document names no
	 * example and counts no wrong exits, so it is read against the #895 bar of 6 with nothing
	 * subtracted. 11 exits (the #895 control arm's figure) pass; 5 exits fail, as they did before.
	 */
	@Test
	fun `a literal schema-version-10 vyhybna document is judged against the 895 bar`(
		@TempDir tmpDir: Path
	) {
		val store = DefaultRunSnapshotStore(root = tmpDir)
		val aggregator = RunReportAggregator(store)
		val armDir = tmpDir.resolve("rule_based")
		Files.createDirectories(armDir)

		for ((exits, passes) in listOf(11 to true, 5 to false)) {
			val file = armDir.resolve("legacy-v10-exits-$exits.json")
			Files.writeString(file, SCHEMA_V10_JSON.replace("\"trainsExited\": 15", "\"trainsExited\": $exits"))
			val legacy = store.readAll(tmpDir).single()

			assertThat(legacy.railwayOutcome.trainsExited, "decoded exits").isEqualTo(exits.toLong())
			assertThat(aggregator.runPassed(legacy), "runPassed at $exits exits").isEqualTo(passes)
			// A distinct file per iteration: delete it, so `readAll().single()` sees exactly one again.
			Files.delete(file)
		}
	}

	// ── Helpers ──────────────────────────────────────────────────────────────

	/** Builds a raw JSON string with a schemaVersion higher than the current one. */
	private fun buildFutureSchemaJson(runId: String): String {
		val snap = runSnapshot(runId = runId)
		// encodeDefaults = true is required: schemaVersion equals its default value, and
		// kotlinx.serialization omits default-valued fields unless told otherwise. Without this,
		// the field would never appear in the JSON and the replace() below would be a silent no-op.
		//
		// The searched-for text is built from CURRENT_SCHEMA_VERSION rather than hardcoded, so a
		// schema bump cannot turn this replacement into a silent no-op that makes the test assert
		// nothing (Issue #834, SP2c.11: the bump from 1 to 2 did exactly that to the literal form).
		return FUTURE_SCHEMA_JSON_CODEC
			.encodeToString(DispatcherRunSnapshot.serializer(), snap)
			.replace(
				"\"schemaVersion\": ${DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION}",
				"\"schemaVersion\": 9999"
			)
	}

	private companion object {
		/** Codec used to build a synthetic future-schema-version JSON document for tests. */
		private val FUTURE_SCHEMA_JSON_CODEC =
			Json {
				prettyPrint = true
				encodeDefaults = true
			}

		/** A schema-version-10 run document; see the test that reads it. */
		private val SCHEMA_V10_JSON =
			"""
			{
				"schemaVersion": 10,
				"runId": "legacy-v10-895-r01",
				"arm": "RULE_BASED",
				"params": {
					"tickPeriodMs": 0,
					"historyN": 3,
					"temperature": 0.0,
					"maxActionsPerTick": 3,
					"model": "",
					"seed": null,
					"inferenceTimeoutSeconds": 30,
					"promptVariant": "",
					"circuitBreakerFailureThreshold": 3,
					"circuitBreakerCooldownSeconds": 60.0
				},
				"totalTicks": 0,
				"ticksByOutcome": { "LLM_ACTIONS": 0, "RULE_FALLBACK": 0, "LLM_NO_OP": 0 },
				"timeoutNoOpByCause": { "DEADLINE_MISS": 0 },
				"llmSuccessRate": 0.0,
				"actionableTickRate": 0.0,
				"noOpRate": 0.0,
				"invalidOutputRate": 0.0,
				"repairSuccessRate": 0.0,
				"emittedByActionType": {},
				"rejectionsByCode": { "UNKNOWN_TRAIN": 0 },
				"applyFailuresByCode": { "ALL_PATHS_BLOCKED": 0 },
				"validAt1": 0.0,
				"correctAt1": null,
				"oracleAgreementAt1": null,
				"latencyP50Ms": null,
				"latencyP95Ms": null,
				"latencyMaxMs": null,
				"actionsByAuthor": { "RULE_BASED": 0, "LLM": 0 },
				"unattributedApplies": 0,
				"terminalFallbackEngaged": false,
				"terminalFallbackTickIndex": null,
				"c7Clean": true,
				"completedNaturally": true,
				"endCause": "NATURAL_COMPLETION",
				"railwayOutcome": {
					"journeysCompleted": 15,
					"trainsEntered": 15,
					"trainsExited": 15,
					"maxConcurrentTrains": 2,
					"blockTransitions": 30,
					"conflicts": 0,
					"failedReservations": 2,
					"unresolvedAtRunEnd": 0
				},
				"loggedFatalSimExceptionCount": null,
				"loggedFatalSimExceptionFirstMessage": null,
				"circuitBreakerState": null,
				"circuitBreakerTotalSkips": null,
				"circuitBreakerOpenCount": null
			}
			""".trimIndent()

		/**
		 * A literal schema-version-1 run document, exactly as `DefaultRunSnapshotStore` wrote it
		 * before SP2c.11 added `railwayOutcome`. Written out in full rather than derived from the
		 * current serializer, because a derived fixture would silently track every future schema
		 * change and stop testing backward compatibility at all.
		 */
		private val SCHEMA_V1_JSON =
			"""
			{
				"schemaVersion": 1,
				"runId": "legacy-v1-001",
				"arm": "RULE_BASED",
				"params": {
					"tickPeriodMs": 500,
					"historyN": 10,
					"temperature": 0.0,
					"maxActionsPerTick": 3,
					"model": "",
					"seed": null
				},
				"totalTicks": 3,
				"ticksByOutcome": { "LLM_ACTIONS": 3 },
				"timeoutNoOpByCause": { "DEADLINE_MISS": 0 },
				"llmSuccessRate": 1.0,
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

		/**
		 * A literal schema-version-3 run document, exactly as `DefaultRunSnapshotStore` wrote it
		 * before Issue #909 added [RunEndCause.TERMINATED_EARLY] (schema version 4). A v3-era store
		 * wrote every headless watchdog kill as `"endCause": "TIMEOUT_ABORT"`; v4 keeps that enum
		 * value so these files stay readable, and this fixture pins that. Written out in full
		 * rather than derived from the current serializer, for the same reason as [SCHEMA_V1_JSON]:
		 * a derived fixture would silently track every future schema/enum change and stop testing
		 * backward compatibility at all. Includes the v3-added `fatalExceptionCount` /
		 * `fatalExceptionFirstMessage` fields and the v2-added `railwayOutcome` /
		 * `inferenceTimeoutSeconds` / `promptVariant` fields exactly as a v3-era store wrote them
		 * with `encodeDefaults = true`.
		 */
		private val SCHEMA_V3_TIMEOUT_ABORT_JSON =
			"""
			{
				"schemaVersion": 3,
				"runId": "legacy-v3-timeout-abort-001",
				"arm": "RULE_BASED",
				"params": {
					"tickPeriodMs": 500,
					"historyN": 10,
					"temperature": 0.0,
					"maxActionsPerTick": 3,
					"model": "",
					"seed": null,
					"inferenceTimeoutSeconds": 30,
					"promptVariant": "unspecified"
				},
				"totalTicks": 3,
				"ticksByOutcome": { "LLM_ACTIONS": 3 },
				"timeoutNoOpByCause": { "DEADLINE_MISS": 0 },
				"llmSuccessRate": 1.0,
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
				"completedNaturally": false,
				"endCause": "TIMEOUT_ABORT",
				"railwayOutcome": {
					"journeysCompleted": null,
					"trainsEntered": null,
					"trainsExited": null,
					"maxConcurrentTrains": null,
					"blockTransitions": null,
					"conflicts": null,
					"failedReservations": null
				},
				"fatalExceptionCount": 0,
				"fatalExceptionFirstMessage": null
			}
			""".trimIndent()

		/** Decoder matching the store's own configuration, used for direct literal-JSON decodes. */
		private val SCHEMA_V3_JSON =
			Json {
				prettyPrint = true
				encodeDefaults = true
				ignoreUnknownKeys = true
			}
	}
}
