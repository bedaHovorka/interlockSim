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
import assertk.assertions.containsOnly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/**
 * A run JSON of schema 13 to 18 still loads and aggregates after Issue #1464 deleted `CONDITION_FAILED`
 * (#1463 Q6, KTL 2). Every such file carries `"CONDITION_FAILED": 0` in `applyFailuresByCode`, because the
 * recorder seeded every entry; the typed decoders skip that name, and the keys new in schema 19 read as not
 * measured.
 */
@DisplayName("Schema-13..18 run JSONs with CONDITION_FAILED load and aggregate (Issue #1464)")
class Schema13RunRecordLoadsTest {
	private val codec = Json { encodeDefaults = true }

	@ParameterizedTest(name = "schema {0}")
	@ValueSource(ints = [13, 14, 15, 16, 17, 18])
	fun `an older file with CONDITION_FAILED loads in the aggregator`(
		version: Int,
		@TempDir dir: Path
	) {
		val current =
			codec
				.parseToJsonElement(
					codec.encodeToString(
						DispatcherRunSnapshot.serializer(),
						runSnapshot(runId = "schema-$version", applyFailures = mapOf(ApplyFailureCode.CONFLICT to 2L))
					)
				).jsonObject
		val legacyFailures =
			JsonObject(current.getValue("applyFailuresByCode").jsonObject + ("CONDITION_FAILED" to JsonPrimitive(0)))
		val older =
			JsonObject(
				current.filterKeys { it !in SCHEMA_19_KEYS } +
					("schemaVersion" to JsonPrimitive(version)) +
					("applyFailuresByCode" to legacyFailures)
			)
		val armDir = dir.resolve("rule_based")
		Files.createDirectories(armDir)
		Files.writeString(armDir.resolve("schema-$version.json"), older.toString())
		val store = DefaultRunSnapshotStore(root = dir)

		val loaded = store.readAll(dir).single()
		val report = RunReportAggregator(store).aggregate(listOf(loaded))

		assertThat(loaded.schemaVersion, name = "schema").isEqualTo(version)
		assertThat(loaded.applyFailuresByCodeTyped().keys.map { it.name }, name = "typed keys")
			.doesNotContain("CONDITION_FAILED")
		assertThat(loaded.applyFailuresByCodeTyped()[ApplyFailureCode.CONFLICT], name = "CONFLICT").isEqualTo(2L)
		assertThat(report.applyFailureCounts[DenialCode.CONFLICT], name = "aggregated CONFLICT").isEqualTo(2L)
		assertThat(report.applyFailureCounts.keys.map { it.name }, name = "aggregated keys")
			.doesNotContain("CONDITION_FAILED")
		assertThat(loaded.denialsByCode, name = "denialsByCode").isNull()
		assertThat(loaded.denials, name = "denials").isNull()
		assertThat(loaded.staleRefusals, name = "staleRefusals").isNull()
	}

	@ParameterizedTest(name = "schema {0}")
	@ValueSource(ints = [13, 18])
	fun `the typed rejection decoder skips a name that no longer exists`(version: Int) {
		val snapshot =
			runSnapshot(runId = "rejections-$version").copy(
				schemaVersion = version,
				rejectionsByCode = mapOf("NO_FREE_PATH" to 3L, "A_RETIRED_NAME" to 1L)
			)

		val typed = snapshot.rejectionsByCodeTyped()

		assertThat(typed.keys.map { it.name }).containsOnly("NO_FREE_PATH")
	}

	private companion object {
		/** The keys schema 19 (Issue #1464) added; an older file has none of them. */
		val SCHEMA_19_KEYS: Set<String> =
			setOf(
				"denialsByCode",
				"denialsByClass",
				"denialsByCodeAndDetail",
				"commitRefusalsByCode",
				"staleRefusals",
				"denials"
			)
	}
}
