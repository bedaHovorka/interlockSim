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
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * The Parameter Sweep tables group by profile, tool names and seeds (Issue #1636): a report never pools runs with
 * different profile ids, `toolNames` or seeds, unless the grid says "pool over seeds"; then it gives one line per seed
 * and one pooled line marked as such.
 */
@DisplayName("#1636 — the sweep report groups by profile, tool names and seeds")
class ParameterSweepSeedPoolingTest {
	private val store =
		mockk<RunSnapshotStore> {
			every { readAll(any<Path>()) } returns emptyList()
		}
	private val aggregator = RunReportAggregator(store)

	private fun llmRun(
		runId: String,
		seed: Long? = null,
		trafficSeed: Long? = null,
		toolNames: List<String>? = null,
		toolMode: String? = null
	): DispatcherRunSnapshot =
		runSnapshot(runId = runId, arm = DispatcherArm.LLM_TOOL_CALLING, model = "qwen", seed = seed)
			.copy(
				example = ExampleNames.SHUNTING_LOOP_AI,
				modelProfile =
					ModelProfileRecord(
						"qwen:1",
						modelfileSha256 = null,
						numPredict = null,
						profileId = "alpha",
						toolMode = toolMode
					),
				toolNames = toolNames,
				commandStream = trafficSeed?.let(::streamWithSeed)
			)

	private fun streamWithSeed(seed: Long) =
		CommandStreamRecord(
			header =
				ReplayHeaderRecord(
					schemaVersion = 1,
					kdiscoVersion = "0.7.0",
					seed = seed,
					dtMax = 1.0,
					networkFileHash = "hash",
					controlStepSimSeconds = 1.0,
					stalenessBound = 1
				),
			requestedEndTime = 60.0,
			trains = emptyList(),
			commands = emptyList(),
			outcome = ReplayOutcomeRecord(emptyList(), emptyMap(), emptyList(), emptyMap())
		)

	/** A rule-based run whose run JSON carries #1641's top-level traffic seed and no command stream. */
	private fun ruleRun(
		runId: String,
		trafficSeed: Long?
	): DispatcherRunSnapshot =
		runSnapshot(runId = runId, arm = DispatcherArm.RULE_BASED)
			.copy(example = ExampleNames.SHUNTING_LOOP, trafficSeed = trafficSeed)

	private fun llmRows(
		runs: List<DispatcherRunSnapshot>,
		poolOverSeeds: Boolean = false,
		arm: DispatcherArm = DispatcherArm.LLM_TOOL_CALLING
	): List<List<String>> {
		val md = aggregator.renderMarkdown(listOf(aggregator.aggregate(runs)), poolOverSeeds)
		return md
			.substringAfter("### Railway Outcomes")
			.substringBefore("### Performance")
			.lines()
			.filter { it.startsWith("| $arm ") }
			.map { line ->
				line
					.split("|")
					.drop(1)
					.dropLast(1)
					.map { it.trim() }
			}
	}

	@Test
	fun `runs with different sampling seeds are separate rows and no row pools them`() {
		val rows = llmRows(listOf(llmRun("a", seed = 1), llmRun("b", seed = 2), llmRun("c", seed = 2)))

		assertThat(rows.map { it[SEED_COLUMN] to it[RUNS_COLUMN] }).containsExactly("1" to "1", "2" to "2")
	}

	@Test
	fun `runs with different traffic seeds are separate rows`() {
		val rows = llmRows(listOf(llmRun("a", trafficSeed = 0), llmRun("b", trafficSeed = 7)))

		assertThat(rows.map { it[EXAMPLE_COLUMN] }).containsExactly(
			"${ExampleNames.SHUNTING_LOOP_AI} (traffic seed 0)",
			"${ExampleNames.SHUNTING_LOOP_AI} (traffic seed 7)"
		)
	}

	@Test
	fun `rule-based runs with different traffic seeds are separate rows - Issue 1641 key`() {
		// A rule-based run records no command stream; its traffic seed is #1641's top-level `trafficSeed` key.
		val rows =
			llmRows(
				listOf(ruleRun("a", trafficSeed = 0), ruleRun("b", trafficSeed = 7), ruleRun("c", trafficSeed = 7)),
				arm = DispatcherArm.RULE_BASED
			)

		assertThat(rows.map { it[EXAMPLE_COLUMN] to it[RUNS_COLUMN] }).containsExactly(
			"${ExampleNames.SHUNTING_LOOP} (traffic seed 0)" to "1",
			"${ExampleNames.SHUNTING_LOOP} (traffic seed 7)" to "2"
		)
	}

	@Test
	fun `runs of one profile in different tool modes are separate rows and name the mode off the inlined one - 1631`() {
		val rows =
			llmRows(
				listOf(
					llmRun("a", toolMode = "INLINED_TOOL_CALLS"),
					llmRun("b", toolMode = "JSON_PLAN"),
					llmRun("c", toolMode = "JSON_PLAN")
				),
				poolOverSeeds = true
			)

		assertThat(rows.map { it[PROFILE_COLUMN] to it[RUNS_COLUMN] }).containsExactly(
			"alpha" to "1",
			"alpha (JSON_PLAN)" to "2"
		)
	}

	@Test
	fun `runs with different tool names are never pooled`() {
		val rows =
			llmRows(
				listOf(llmRun("a", toolNames = listOf("set_route")), llmRun("b", toolNames = listOf("approve_train"))),
				poolOverSeeds = true
			)

		assertThat(rows.map { it[RUNS_COLUMN] }).containsExactly("1", "1")
	}

	@Test
	fun `a grid that pools over seeds gives one line per seed and one pooled line marked as such`() {
		val runs =
			listOf(
				llmRun("a", seed = 1, trafficSeed = 0),
				llmRun("b", seed = 2, trafficSeed = 0),
				llmRun("c", seed = 2, trafficSeed = 7)
			)

		val rows = llmRows(runs, poolOverSeeds = true)

		assertThat(rows.size).isEqualTo(4)
		val pooled = rows.filter { it[SEED_COLUMN].startsWith("pooled") }
		assertThat(pooled.map { Triple(it[SEED_COLUMN], it[EXAMPLE_COLUMN], it[RUNS_COLUMN]) })
			.containsExactly(Triple("pooled over 3 seed sets", ExampleNames.SHUNTING_LOOP_AI, "3"))
	}

	@Test
	fun `a grid that pools over seeds adds no pooled line for a cell with one seed`() {
		val rows = llmRows(listOf(llmRun("a", seed = 1), llmRun("b", seed = 1)), poolOverSeeds = true)

		assertThat(rows.filter { it[SEED_COLUMN].startsWith("pooled") }).isEmpty()
	}

	@Test
	fun `the budget lines of a pooled grid count every run once, as the unpooled report does`() {
		val runs =
			listOf(
				llmRun("a", seed = 1).copy(processWallSeconds = 10.0, endCause = RunEndCause.TIMEOUT_ABORT),
				llmRun("b", seed = 2).copy(processWallSeconds = 20.0),
				llmRun("c", seed = 2).copy(processWallSeconds = 30.0)
			)

		fun budgetLines(poolOverSeeds: Boolean): List<String> =
			aggregator
				.renderMarkdown(listOf(aggregator.aggregate(runs)), poolOverSeeds)
				.substringAfter("Wall-time budget")
				.lines()
				.filter { it.startsWith("- Whole run") || it.startsWith("- Kernel only") || it.startsWith("- Aborted runs") }

		val pooled = budgetLines(poolOverSeeds = true)

		assertThat(pooled.size).isEqualTo(3)
		assertThat(pooled).isEqualTo(budgetLines(poolOverSeeds = false))
		assertThat(pooled.single { it.startsWith("- Aborted runs") }).contains("): 1;")
	}

	@Test
	fun `each pooled line follows its own group's per-seed rows`() {
		val runs =
			listOf(
				llmRun("a", seed = 1),
				llmRun("b", seed = 2),
				llmRun("c", seed = 1).copy(example = ExampleNames.CERVENY_UJEZD_AI),
				llmRun("d", seed = 2).copy(example = ExampleNames.CERVENY_UJEZD_AI)
			)

		val rows = llmRows(runs, poolOverSeeds = true)

		assertThat(rows.map { it[EXAMPLE_COLUMN] to it[SEED_COLUMN].startsWith("pooled") }).containsExactly(
			ExampleNames.CERVENY_UJEZD_AI to false,
			ExampleNames.CERVENY_UJEZD_AI to false,
			ExampleNames.CERVENY_UJEZD_AI to true,
			ExampleNames.SHUNTING_LOOP_AI to false,
			ExampleNames.SHUNTING_LOOP_AI to false,
			ExampleNames.SHUNTING_LOOP_AI to true
		)
	}

	@Test
	fun `the legend explains the pooled lines only in a pooled report`() {
		val runs = listOf(llmRun("a", seed = 1), llmRun("b", seed = 2))

		val pooled = aggregator.renderMarkdown(listOf(aggregator.aggregate(runs)), poolOverSeeds = true)
		val unpooled = aggregator.renderMarkdown(listOf(aggregator.aggregate(runs)), poolOverSeeds = false)

		assertThat(pooled).contains(
			"- **Pooled lines (issue #1636)** — a line whose Seed reads `pooled over n seed sets` follows the " +
				"per-seed rows of its group"
		)
		assertThat(pooled).contains("repeat the runs those per-seed rows already count")
		assertThat(pooled).contains("not the arm's verdict")
		assertThat(unpooled).doesNotContain("Pooled lines (issue #1636)")
	}

	private companion object {
		const val SEED_COLUMN = 6
		const val EXAMPLE_COLUMN = 11
		const val PROFILE_COLUMN = 12
		const val RUNS_COLUMN = 13
	}
}
