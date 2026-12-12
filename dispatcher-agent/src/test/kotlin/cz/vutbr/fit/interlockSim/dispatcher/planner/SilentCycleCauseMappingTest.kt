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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.random.Random

/**
 * The written mapping of Issue #1635 (decision 6 of the #1413 ruling): every [TickOutcome] and [TimeoutNoOpCause]
 * source key maps to exactly one [SilentCycleCause] (or to none when the cycle is not silent), the table in the
 * [SilentCycleCause] KDoc says the same as the code, and the causes of a run sum to its silent cycles.
 */
@DisplayName("Every source key maps to exactly one silent-cycle cause (Issue #1635)")
class SilentCycleCauseMappingTest {
	private companion object {
		const val SCHEMA_OF_1413 = 25
		const val SCHEMA_OF_1635 = 26
		const val SOURCE = "src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/planner/SilentCycleCause.kt"
		val ROW = Regex("""^\s*\*\s*\|\s*`(ticksByOutcome|timeoutNoOpByCause)\[([A-Z_]+)]`\s*\|([^|]+)\|([^|]+)\|""")
	}

	/** The KDoc table rows: source key to the two cause columns (schema 26 on, schema 17-25). */
	private fun tableRows(): Map<String, Pair<String, String>> =
		File(SOURCE)
			.readLines()
			.mapNotNull { ROW.find(it) }
			.associate { match ->
				val (map, key, current, legacy) = match.destructured
				"$map[$key]" to (current.trim() to legacy.trim())
			}

	private fun expectedColumn(cause: SilentCycleCause?): String = cause?.name ?: "not silent"

	@Test
	fun `the KDoc table has a row for every TickOutcome and every TimeoutNoOpCause key`() {
		val rows = tableRows()
		TickOutcome.entries.forEach {
			assertThat(rows["ticksByOutcome[${it.name}]"], name = "row for outcome ${it.name}").isNotNull()
		}
		TimeoutNoOpCause.entries.forEach {
			assertThat(rows["timeoutNoOpByCause[${it.name}]"], name = "row for cause ${it.name}").isNotNull()
		}
		assertThat(rows.size).isEqualTo(TickOutcome.entries.size + TimeoutNoOpCause.entries.size)
	}

	@Test
	fun `each outcome row says what the code maps for both schema columns`() {
		val rows = tableRows()
		TickOutcome.entries.forEach { outcome ->
			val (current, legacy) = rows.getValue("ticksByOutcome[${outcome.name}]")
			val expected =
				if (outcome == TickOutcome.TIMEOUT_NOOP) {
					"by its cause" to "by its cause"
				} else {
					expectedColumn(SilentCycleCause.ofOutcome(outcome, SCHEMA_OF_1635)) to
						expectedColumn(SilentCycleCause.ofOutcome(outcome, SCHEMA_OF_1413))
				}
			assertThat(current to legacy, name = outcome.name).isEqualTo(expected)
		}
	}

	@Test
	fun `each timeout-cause row says what the code maps for both schema columns`() {
		val rows = tableRows()
		TimeoutNoOpCause.entries.forEach { cause ->
			val (current, legacy) = rows.getValue("timeoutNoOpByCause[${cause.name}]")
			assertThat(current, name = "${cause.name} from schema 26")
				.isEqualTo(SilentCycleCause.ofTimeoutNoOpCause(cause, SCHEMA_OF_1635).name)
			val legacyCause = SilentCycleCause.ofTimeoutNoOpCause(cause, SCHEMA_OF_1413)
			val legacyExpected = if (legacyCause.isCarriedAt(SCHEMA_OF_1413)) legacyCause.name else "(no key)"
			assertThat(legacy, name = "${cause.name} up to schema 25").isEqualTo(legacyExpected)
		}
	}

	@Test
	fun `every cause of the current schema has a source key and EMPTY_PLAN is not written any more`() {
		val reached =
			TickOutcome.entries.mapNotNull { SilentCycleCause.ofOutcome(it) }.toSet() +
				TimeoutNoOpCause.entries.map { SilentCycleCause.ofTimeoutNoOpCause(it) }
		assertThat(reached).isEqualTo(SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).toSet())
		assertThat(SilentCycleCause.EMPTY_PLAN.isCarriedAt(SCHEMA_OF_1635)).isFalse()
		assertThat(SilentCycleCause.EMPTY_PLAN.isCarriedAt(SCHEMA_OF_1413)).isTrue()
	}

	@Test
	fun `the causes of a run sum to its silent cycles, each counted once`() {
		val random = Random(1635)
		repeat(50) {
			val byOutcome = TickOutcome.entries.associate { it.name to random.nextLong(0, 20) }.toMutableMap()
			val byCause = TimeoutNoOpCause.entries.associate { it.name to random.nextLong(0, 20) }
			byOutcome[TickOutcome.TIMEOUT_NOOP.name] = byCause.values.sum()
			val silentCycles =
				TickOutcome.entries.filter { SilentCycleCause.isSilent(it) }.sumOf { byOutcome.getValue(it.name) }

			val counts = SilentCycleCause.countsFrom(byOutcome, byCause)

			assertThat(counts.values.sum()).isEqualTo(silentCycles)
			assertThat(counts.keys).isEqualTo(
				SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).map { it.name }.toSet()
			)
		}
	}

	@Test
	fun `one cycle has exactly one cause, or none when it acted`() {
		assertThat(SilentCycleCause.of(TickOutcome.TIMEOUT_NOOP, TimeoutNoOpCause.TRANSPORT))
			.isEqualTo(SilentCycleCause.TRANSPORT)
		assertThat(SilentCycleCause.of(TickOutcome.LLM_EXCEPTION, null)).isEqualTo(SilentCycleCause.EXCEPTION)
		assertThat(SilentCycleCause.of(TickOutcome.LLM_ACTIONS, null)).isNull()
		assertThat(SilentCycleCause.of(TickOutcome.TIMEOUT_WITH_EMERGENCY, null)).isNull()
	}

	@Test
	fun `an old run JSON with EMPTY_PLAN still loads and maps by the written rule`() {
		// A schema-25 file: a well-formed silent answer and an unparseable one were both EMPTY_UNPARSEABLE then,
		// and an all-moving silence counted as an empty plan too.
		val ticks =
			TickOutcome.entries.associate { it.name to 0L } +
				mapOf(
					TickOutcome.TIMEOUT_NOOP.name to 3L,
					TickOutcome.LLM_SILENT_ALL_MOVING.name to 2L,
					TickOutcome.LLM_EXCEPTION.name to 1L
				)
		val causes =
			mapOf(
				TimeoutNoOpCause.DEADLINE_MISS.name to 1L,
				TimeoutNoOpCause.EMPTY_UNPARSEABLE.name to 2L
			)
		val written = SilentCycleCause.countsFrom(ticks, causes, SCHEMA_OF_1413)
		val file =
			runSnapshot(arm = DispatcherArm.LLM_TOOL_CALLING).copy(
				schemaVersion = SCHEMA_OF_1413,
				totalTicks = ticks.values.sum(),
				ticksByOutcome = ticks,
				timeoutNoOpByCause = causes,
				silentCyclesByCause = written
			)
		val json = Json { encodeDefaults = true }

		val read = json.decodeFromString(DispatcherRunSnapshot.serializer(), json.encodeToString(file))

		assertThat(read.silentCyclesByCause).isEqualTo(
			mapOf(
				"TIMEOUT" to 1L,
				"THINKING_TRUNCATED" to 0L,
				"EMPTY_PLAN" to 4L,
				"NO_OP" to 0L,
				"EXCEPTION" to 1L,
				"BREAKER_OPEN" to 0L
			)
		)
		assertThat(
			SilentCycleCause.countsFrom(read.ticksByOutcome, read.timeoutNoOpByCause, read.schemaVersion)
		).isEqualTo(read.silentCyclesByCause)
	}
}
