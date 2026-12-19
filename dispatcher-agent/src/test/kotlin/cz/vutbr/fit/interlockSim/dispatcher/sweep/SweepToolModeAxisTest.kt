/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.sweep

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The tool-mode axis of `aiSweep` (Issue #1631 item 5; ruling of #1636 fork 2): a first-class axis set by the plain
 * `-Dinterlocksim.dispatcher.toolMode` flag, not a profile override, so a campaign grid takes it and the run keeps
 * `profileMatch`. The `llmSeed` refusal of #1636 is reused unchanged: it reads the cell's effective tool mode.
 */
@DisplayName("#1631 — aiSweep tool-mode axis")
class SweepToolModeAxisTest {
	@TempDir
	lateinit var outputRoot: Path

	private val mainClass = "cz.vutbr.fit.interlockSim.MainKt"

	private class RecordingRunner : SweepProcessRunner {
		val launched = mutableListOf<SweepProcessRequest>()

		override fun run(request: SweepProcessRequest): SweepProcessResult {
			launched += request
			return SweepProcessResult(exitCode = 0, timedOut = false)
		}
	}

	private fun driver(runner: SweepProcessRunner) =
		AiSweepDriver(store = DefaultRunSnapshotStore(outputRoot), processRunner = runner, preflight = { null })

	private fun grid(
		axes: SweepAxes,
		campaign: Boolean = false
	) = SweepGrid(endTimeSeconds = 60, repeat = 1, perRunTimeoutSeconds = 30, axes = axes, campaign = campaign)

	@Test
	fun `a tool-mode axis gives one cell per mode and each child gets the plain tool-mode flag`() {
		val runner = RecordingRunner()
		val grid = grid(SweepAxes(profile = listOf(THINKINGCAP), toolMode = listOf("INLINED_TOOL_CALLS", "JSON_PLAN")))

		driver(runner).run(grid, outputRoot, mainClass)

		assertThat(runner.launched.map { it.systemProperties[DispatcherModelProfiles.PROP_TOOL_MODE] })
			.containsExactly("INLINED_TOOL_CALLS", "JSON_PLAN")
	}

	@Test
	fun `the run id carries the tool mode only when it is set`() {
		val cells = grid(SweepAxes(profile = listOf(THINKINGCAP), toolMode = listOf("", "NATIVE_TOOL_RESULTS"))).axes.cells()

		assertThat(cells.map { it.toolMode }).containsExactly(null, ToolMode.NATIVE_TOOL_RESULTS)
		assertThat(cells[0].slug).doesNotContain("_tm-")
		assertThat(cells[1].slug).isEqualTo(
			"ex-shuntingLoopAI_m-default_t-default_p-0_h-3_a-default_it-default_pv-default_pr-thinkingcap-qwen-dispatcher" +
				"_tm-NATIVE_TOOL_RESULTS"
		)
		assertThat(cells[0].systemProperties("r", "o")[DispatcherModelProfiles.PROP_TOOL_MODE]).isNull()
	}

	@Test
	fun `a tool mode is no profile override so a campaign grid takes it`() {
		val runner = RecordingRunner()
		val grid = grid(SweepAxes(profile = listOf(THINKINGCAP), toolMode = listOf("JSON_PLAN")), campaign = true)

		assertThat(
			grid.axes
				.cells()
				.single()
				.profileOverrides()
		).isEmpty()
		driver(runner).run(grid, outputRoot, mainClass)

		assertThat(runner.launched.map { it.systemProperties.getValue(DispatcherRunConfig.PROP_RUN_ID) })
			.containsExactly(
				grid.axes
					.cells()
					.single()
					.runId(1)
			)
	}

	@Test
	fun `a sampling seed is taken by a cell whose tool-mode axis is JSON_PLAN and recorded`() {
		val runner = RecordingRunner()
		val grid = grid(SweepAxes(profile = listOf(THINKINGCAP), toolMode = listOf("JSON_PLAN"), llmSeed = listOf(7L)))

		driver(runner).run(grid, outputRoot, mainClass)

		assertThat(runner.launched.single().systemProperties[DispatcherModelProfiles.PROP_TOOL_MODE]).isEqualTo("JSON_PLAN")
		assertThat(
			grid.axes
				.cells()
				.single()
				.runParameters()
				.seed
		).isEqualTo(7L)
	}

	@Test
	fun `a sampling seed on an inlined tool-mode cell is still refused with the #1636 message`() {
		val grid =
			grid(SweepAxes(profile = listOf(THINKINGCAP), toolMode = listOf("INLINED_TOOL_CALLS"), llmSeed = listOf(7L)))

		assertFailure { driver(RecordingRunner()).run(grid, outputRoot, mainClass) }
			.isInstanceOf<SweepGridException>()
			.messageContains("the sampling seed works only in JSON_PLAN")
	}

	@Test
	fun `a tool mode the cell's profile does not load with is refused before the first run`() {
		val runner = RecordingRunner()
		// The default profile runs the V1 prompt variant: JSON_PLAN exists on the V2 surface only.
		val grid = grid(SweepAxes(profile = listOf(QWEN), toolMode = listOf("JSON_PLAN")))

		assertFailure { driver(runner).run(grid, outputRoot, mainClass, dryRun = true) }
			.isInstanceOf<SweepGridException>()
			.messageContains("tool mode JSON_PLAN")
		assertThat(runner.launched).isEmpty()
	}

	@Test
	fun `a tool mode on a rule-based example is refused`() {
		val grid = grid(SweepAxes(example = listOf(ExampleNames.SHUNTING_LOOP), toolMode = listOf("JSON_PLAN")))

		assertFailure { driver(RecordingRunner()).run(grid, outputRoot, mainClass, dryRun = true) }
			.isInstanceOf<SweepGridException>()
			.messageContains("takes no tool mode")
	}

	@Test
	fun `an unknown tool mode does not load`() {
		val file = outputRoot.resolve("grid.json")
		Files.writeString(file, """{"axes":{"toolMode":["SMOKE_SIGNALS"]}}""")

		assertFailure { SweepGrid.load(file) }.isInstanceOf<SweepGridException>().messageContains("toolMode")
	}

	private companion object {
		const val QWEN = "qwen25-7b-instruct"
		const val THINKINGCAP = "thinkingcap-qwen-dispatcher"
	}
}
