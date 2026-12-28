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
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The profile axis and the two seed axes of `aiSweep` (Issue #1636): the LLM sampling seed `llmSeed` and the traffic
 * seed `trafficSeed`. No JVM is forked and no model is contacted: the [SweepProcessRunner] seam records each launch.
 */
@DisplayName("#1636 — aiSweep profile axis, sampling seed and traffic seed")
class SweepProfileAndSeedAxesTest {
	@TempDir
	lateinit var outputRoot: Path

	private val mainClass = "cz.vutbr.fit.interlockSim.MainKt"

	/** A profile set with one JSON-plan profile beside the shipped ones' default tag. */
	private val jsonPlanProfiles: DispatcherModelProfiles =
		DispatcherModelProfiles.load(
			(
				"plain.tag=qwen2.5:7b-instruct\nplain.promptVariant=REVISED\n" +
					"planner.tag=planner:1\nplanner.toolMode=JSON_PLAN\nplanner.promptVariant=V2\n"
			).byteInputStream()
		)

	private class RecordingRunner : SweepProcessRunner {
		val launched = mutableListOf<SweepProcessRequest>()

		override fun run(request: SweepProcessRequest): SweepProcessResult {
			launched += request
			return SweepProcessResult(exitCode = 0, timedOut = false)
		}
	}

	private fun driver(
		runner: SweepProcessRunner,
		profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped
	) = AiSweepDriver(
		store = DefaultRunSnapshotStore(outputRoot),
		processRunner = runner,
		preflight = { null },
		profiles = profiles
	)

	private fun grid(
		axes: SweepAxes,
		campaign: Boolean = false
	) = SweepGrid(endTimeSeconds = 60, repeat = 1, perRunTimeoutSeconds = 30, axes = axes, campaign = campaign)

	// ── Profile axis ──────────────────────────────────────────────────────────

	@Test
	fun `a profile axis gives one cell per profile and each child gets the profile flag`() {
		val runner = RecordingRunner()
		val grid = grid(SweepAxes(profile = listOf(QWEN, THINKINGCAP)))

		assertThat(grid.axes.cells().map { it.profile }).containsExactly(QWEN, THINKINGCAP)
		driver(runner).run(grid, outputRoot, mainClass)

		assertThat(runner.launched.map { it.systemProperties[DispatcherModelProfiles.PROP_PROFILE] })
			.containsExactly(QWEN, THINKINGCAP)
		assertThat(runner.launched.all { DispatcherRunConfig.PROP_MODEL !in it.systemProperties }, "no model flag")
			.isTrue()
	}

	@Test
	fun `a profile cell that leaves the profile-owned axes unset sends no override flag`() {
		val runner = RecordingRunner()
		driver(runner).run(grid(SweepAxes(profile = listOf(QWEN))), outputRoot, mainClass)

		val flags = runner.launched.single().systemProperties
		assertThat(flags.keys).doesNotContain(DispatcherRunConfig.PROP_MAX_ACTIONS_PER_TICK)
		assertThat(flags.keys).doesNotContain(DispatcherRunConfig.PROP_TEMPERATURE)
		assertThat(
			grid(SweepAxes(profile = listOf(QWEN)))
				.axes
				.cells()
				.single()
				.profileOverrides()
		).isEmpty()
	}

	@Test
	fun `a cell without a profile keeps its run id and flags`() {
		val cell = SweepAxes().cells().single()

		assertThat(cell.slug).isEqualTo("ex-shuntingLoopAI_m-default_t-default_p-0_h-3_a-3_it-default_pv-default")
		assertThat(cell.systemProperties("r", "o")[DispatcherRunConfig.PROP_MAX_ACTIONS_PER_TICK]).isEqualTo("3")
	}

	@Test
	fun `the run id carries the raw-safe profile id and the seeds only when they are set`() {
		val cell = grid(SweepAxes(profile = listOf(QWEN), trafficSeed = listOf(7L))).axes.cells().single()

		assertThat(cell.slug).isEqualTo(
			"ex-shuntingLoopAI_m-default_t-default_p-0_h-3_a-default_it-default_pv-default_pr-qwen25-7b-instruct_ts-7"
		)
	}

	@Test
	fun `a cell with both a profile and a model is refused before the first run`() {
		val runner = RecordingRunner()

		assertFailure {
			driver(runner).run(grid(SweepAxes(profile = listOf(QWEN), model = listOf("qwen2.5:7b"))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("names both the profile")
		assertThat(runner.launched).isEmpty()
	}

	@Test
	fun `a dry run refuses the same grid`() {
		assertFailure {
			driver(RecordingRunner()).run(
				grid(SweepAxes(profile = listOf(QWEN), model = listOf("qwen2.5:7b"))),
				outputRoot,
				mainClass,
				dryRun = true
			)
		}.isInstanceOf<SweepGridException>()
	}

	@Test
	fun `a profile id that names no profile is refused before the first run`() {
		assertFailure {
			driver(RecordingRunner()).run(grid(SweepAxes(profile = listOf("nope"))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("names no shipped model profile")
	}

	// ── Profile overrides ─────────────────────────────────────────────────────

	@Test
	fun `a profile override in an exploratory grid runs and lists the overridden keys`() {
		val runner = RecordingRunner()
		val grid = grid(SweepAxes(profile = listOf(QWEN), temperature = listOf(0.5), maxActionsPerTick = listOf(2)))

		driver(runner).run(grid, outputRoot, mainClass)

		assertThat(runner.launched).hasSize(1)
		assertThat(
			grid.axes
				.cells()
				.single()
				.profileOverrides()
		).containsExactly("maxActionsPerTick", "temperature")
	}

	@Test
	fun `the same override in a campaign grid is refused before the first run`() {
		val runner = RecordingRunner()

		assertFailure {
			driver(
				runner
			).run(grid(SweepAxes(profile = listOf(QWEN), temperature = listOf(0.5)), campaign = true), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("overrides the profile")
		assertThat(runner.launched).isEmpty()
	}

	@Test
	fun `a value equal to the profile's own is no override and a campaign grid runs it`() {
		// TSE ruling F3 (#1630 findings): a-3 on the default profile, whose maxActionsPerTick is 3.
		val runner = RecordingRunner()
		val grid = grid(SweepAxes(profile = listOf(QWEN), maxActionsPerTick = listOf(3)), campaign = true)

		assertThat(
			grid.axes
				.cells()
				.single()
				.profileOverrides()
		).isEmpty()
		driver(runner).run(grid, outputRoot, mainClass)
		assertThat(runner.launched).hasSize(1)
	}

	@Test
	fun `a value that differs from the profile's own is an override and a campaign grid refuses it`() {
		val grid = grid(SweepAxes(profile = listOf(QWEN), maxActionsPerTick = listOf(2)), campaign = true)

		assertThat(
			grid.axes
				.cells()
				.single()
				.profileOverrides()
		).containsExactly("maxActionsPerTick")
		assertFailure {
			driver(RecordingRunner()).run(grid, outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("overrides the profile")
	}

	@Test
	fun `a campaign grid allows the V2 prompt variant on the default profile`() {
		val runner = RecordingRunner()

		driver(
			runner
		).run(grid(SweepAxes(profile = listOf(QWEN), promptVariant = listOf("V2")), campaign = true), outputRoot, mainClass)

		assertThat(runner.launched).hasSize(1)
	}

	@Test
	fun `a campaign grid refuses a prompt variant override on another profile`() {
		// A non-default profile on REVISED: BASELINE differs from its own variant (V2 would be ThinkingCap's own, F3).
		val profiles =
			DispatcherModelProfiles.load(
				"plain.tag=qwen2.5:7b-instruct\nplain.promptVariant=REVISED\nother.tag=other:1\nother.promptVariant=REVISED\n"
					.byteInputStream()
			)
		assertFailure {
			driver(RecordingRunner(), profiles).run(
				grid(SweepAxes(profile = listOf("other"), promptVariant = listOf("BASELINE")), campaign = true),
				outputRoot,
				mainClass
			)
		}.isInstanceOf<SweepGridException>().messageContains("overrides the profile")
	}

	@Test
	fun `a profile that does not load with the cell's values is refused before the first run`() {
		val runner = RecordingRunner()

		assertFailure {
			driver(
				runner
			).run(grid(SweepAxes(profile = listOf(THINKINGCAP), promptVariant = listOf("REVISED"))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("does not load with the cell's values")
		assertThat(runner.launched).isEmpty()
	}

	// ── LLM sampling seed ─────────────────────────────────────────────────────

	@Test
	fun `a sampling seed on a cell that is not in the JSON-plan mode is refused before the first run`() {
		val runner = RecordingRunner()

		assertFailure {
			driver(runner).run(grid(SweepAxes(profile = listOf(QWEN), llmSeed = listOf(7L))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("JSON_PLAN")
		assertThat(runner.launched).isEmpty()
	}

	@Test
	fun `a sampling seed on a JSON-plan cell reaches the child and its abort snapshot`() {
		val runner = RecordingRunner()
		val grid = grid(SweepAxes(profile = listOf("planner"), llmSeed = listOf(7L, 8L)))

		driver(runner, jsonPlanProfiles).run(grid, outputRoot, mainClass)

		assertThat(runner.launched.map { it.systemProperties[DispatcherRunConfig.PROP_SAMPLING_SEED] })
			.containsExactly("7", "8")
		assertThat(grid.axes.cells().map { it.runParameters(jsonPlanProfiles).seed }).containsExactly(7L, 8L)
	}

	@Test
	fun `a JSON-plan cell without a sampling seed records the run's default seed`() {
		val cell = grid(SweepAxes(profile = listOf("planner"))).axes.cells().single()

		assertThat(cell.runParameters(jsonPlanProfiles).seed).isEqualTo(DispatcherRunConfig.DEFAULT_SAMPLING_SEED)
	}

	@Test
	fun `a tool-calling cell records no sampling seed`() {
		assertThat(
			SweepAxes()
				.cells()
				.single()
				.runParameters()
				.seed
		).isNull()
	}

	// ── Traffic seed ──────────────────────────────────────────────────────────

	@Test
	fun `a traffic seed reaches the child as the fourth example argument`() {
		val runner = RecordingRunner()

		driver(
			runner
		).run(
			grid(SweepAxes(example = listOf(ExampleNames.SHUNTING_LOOP), trafficSeed = listOf(0L, 7L))),
			outputRoot,
			mainClass
		)

		assertThat(runner.launched.map { it.trafficSeed }).containsExactly(0L, 7L)
	}

	@Test
	fun `a cell without a traffic seed passes no fourth argument`() {
		val runner = RecordingRunner()

		driver(runner).run(grid(SweepAxes(example = listOf(ExampleNames.SHUNTING_LOOP))), outputRoot, mainClass)

		assertThat(runner.launched.single().trafficSeed).isNull()
	}

	@Test
	fun `a traffic seed on an example that takes no seed is refused before the first run`() {
		val runner = RecordingRunner()

		assertFailure {
			driver(runner).run(
				grid(SweepAxes(example = listOf(ExampleNames.MULTI_TRAIN_LOOP), trafficSeed = listOf(7L))),
				outputRoot,
				mainClass
			)
		}.isInstanceOf<SweepGridException>().messageContains("takes no traffic seed")
		assertThat(runner.launched).isEmpty()
	}

	// ── Run id collisions ─────────────────────────────────────────────────────

	@Test
	fun `two cells whose run ids collide after sanitising are refused before the first run`() {
		val runner = RecordingRunner()

		assertFailure {
			driver(runner).run(grid(SweepAxes(model = listOf("a/b", "a:b"))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("collide")
		assertThat(runner.launched).isEmpty()
	}

	@Test
	fun `a timed-out profile run records its profile's values in the abort snapshot`() {
		val failing = SweepProcessRunner { SweepProcessResult(exitCode = null, timedOut = true) }
		driver(failing).run(grid(SweepAxes(profile = listOf(QWEN))), outputRoot, mainClass)

		val snapshot = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot).single()
		assertThat(snapshot.endCause).isEqualTo(RunEndCause.TIMEOUT_ABORT)
		assertThat(snapshot.arm).isEqualTo(DispatcherArm.LLM_TOOL_CALLING)
		assertThat(snapshot.params.promptVariant).isEqualTo(PromptVariant.REVISED.name)
		assertThat(snapshot.runId).isEqualTo(grid(SweepAxes(profile = listOf(QWEN))).expand().single().runId)
	}

	@Test
	fun `an aborted run shares its cell row with its successful sibling and counts in its Runs`() {
		val grid =
			SweepGrid(
				endTimeSeconds = 60,
				repeat = 2,
				perRunTimeoutSeconds = 30,
				axes = SweepAxes(profile = listOf(QWEN), trafficSeed = listOf(3L))
			)
		val cell = grid.axes.cells().single()
		var launches = 0
		val firstCompletesSecondTimesOut =
			SweepProcessRunner { request ->
				launches++
				if (launches > 1) return@SweepProcessRunner SweepProcessResult(exitCode = null, timedOut = true)
				// What a real child of this cell records: its profile, its tool surface and its traffic seed.
				val runId = request.systemProperties.getValue(DispatcherRunConfig.PROP_RUN_ID)
				DefaultRunSnapshotStore(outputRoot).write(
					abortedSnapshot(runId, DispatcherArm.LLM_TOOL_CALLING, cell.runParameters(), RunEndCause.NATURAL_COMPLETION)
						.copy(
							example = ExampleNames.SHUNTING_LOOP_AI,
							modelProfile =
								ModelProfileRecord(
									tag = cell.runParameters().model,
									modelfileSha256 = "hash",
									numPredict = 512,
									profileId = QWEN,
									profileOverrides = emptyList()
								),
							toolSurface = PromptVariant.REVISED.toolSurface.name,
							toolNames = PromptVariant.REVISED.toolSurface.toolNames,
							trafficSeed = 3L
						)
				)
				SweepProcessResult(exitCode = 0, timedOut = false)
			}

		driver(firstCompletesSecondTimesOut).run(grid, outputRoot, mainClass)

		val rows =
			Files
				.readString(outputRoot.resolve("report.md"))
				.substringAfter("### Railway Outcomes")
				.substringBefore("### Performance")
				.lines()
				.filter { it.startsWith("| ${DispatcherArm.LLM_TOOL_CALLING} ") }
		assertThat(rows).hasSize(1)
		assertThat(rows.single().split("|").map { it.trim() }[RUNS_COLUMN]).isEqualTo("2")
	}

	@Test
	fun `an aborted run carries the identity a real child of its cell records`() {
		val failing = SweepProcessRunner { SweepProcessResult(exitCode = null, timedOut = true) }
		driver(failing).run(
			grid(SweepAxes(example = listOf(ExampleNames.SHUNTING_LOOP_AI, ExampleNames.SHUNTING_LOOP), profile = listOf(QWEN))),
			outputRoot,
			mainClass
		)

		val byArm = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot).associateBy { it.arm }
		val llm = byArm.getValue(DispatcherArm.LLM_TOOL_CALLING)
		assertThat(llm.modelProfile?.profileId).isEqualTo(QWEN)
		assertThat(llm.modelProfile?.profileOverrides).isEqualTo(emptyList())
		assertThat(llm.modelProfile?.profileMatch).isNull()
		assertThat(llm.toolNames).isEqualTo(PromptVariant.REVISED.toolSurface.toolNames)
		assertThat(llm.trafficSeed).isEqualTo(0L)
		val rule = byArm.getValue(DispatcherArm.RULE_BASED)
		assertThat(rule.modelProfile).isNull()
		assertThat(rule.toolNames).isNull()
		assertThat(rule.trafficSeed).isEqualTo(0L)
	}

	@Test
	fun `an aborted run of an example without a traffic seed records none`() {
		val failing = SweepProcessRunner { SweepProcessResult(exitCode = null, timedOut = true) }
		driver(failing).run(grid(SweepAxes(example = listOf(ExampleNames.MULTI_TRAIN_LOOP))), outputRoot, mainClass)

		assertThat(
			DefaultRunSnapshotStore(outputRoot)
				.readAll(outputRoot)
				.single()
				.trafficSeed
		).isNull()
	}

	// ── Seeds and profiles on the arms without an LLM ─────────────────────────

	@Test
	fun `a rule-based cell ignores the sampling seed and the profile and does not multiply`() {
		val runner = RecordingRunner()
		val grid =
			grid(
				SweepAxes(
					example = listOf(ExampleNames.SHUNTING_LOOP_AI, ExampleNames.SHUNTING_LOOP, ExampleNames.MULTI_TRAIN_LOOP),
					profile = listOf("planner"),
					llmSeed = listOf(1L, 2L)
				)
			)

		driver(runner, jsonPlanProfiles).run(grid, outputRoot, mainClass)

		val cells = grid.axes.cells()
		assertThat(cells.map { Triple(it.example, it.profile, it.llmSeed) }).containsExactly(
			Triple(ExampleNames.SHUNTING_LOOP_AI, "planner", 1L),
			Triple(ExampleNames.SHUNTING_LOOP_AI, "planner", 2L),
			Triple(ExampleNames.SHUNTING_LOOP, null, null),
			Triple(ExampleNames.MULTI_TRAIN_LOOP, null, null)
		)
		assertThat(runner.launched).hasSize(4)
		val ruleFlags = runner.launched.first { it.exampleName == ExampleNames.SHUNTING_LOOP }.systemProperties
		assertThat(ruleFlags.keys).doesNotContain(DispatcherRunConfig.PROP_SAMPLING_SEED)
		assertThat(ruleFlags.keys).doesNotContain(DispatcherModelProfiles.PROP_PROFILE)
	}

	// ── Repeated axis values ──────────────────────────────────────────────────

	@Test
	fun `an axis with a repeated value is refused before the first run, naming the axis and the value`() {
		val runner = RecordingRunner()

		assertFailure {
			driver(runner, jsonPlanProfiles).run(
				grid(SweepAxes(profile = listOf("planner"), llmSeed = listOf(1L, 1L))),
				outputRoot,
				mainClass,
				dryRun = true
			)
		}.isInstanceOf<SweepGridException>().messageContains("The axis llmSeed repeats the value 1")
		assertFailure {
			driver(runner).run(grid(SweepAxes(temperature = listOf(0.5, 0.5))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("The axis temperature repeats the value 0.5")
		assertFailure {
			driver(runner, jsonPlanProfiles).run(
				grid(SweepAxes(profile = listOf("planner"), toolMode = listOf("JSON_PLAN", "JSON_PLAN"))),
				outputRoot,
				mainClass,
				dryRun = true
			)
		}.isInstanceOf<SweepGridException>().messageContains("The axis toolMode repeats the value JSON_PLAN")
		// A variant name is read without regard to case, so these two spellings are one value.
		assertFailure {
			driver(runner).run(grid(SweepAxes(promptVariant = listOf("V2", "v2"))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("The axis promptVariant repeats the value V2")
		// Two blank spellings are one unset value in a cell, so the repeat check must read them the same way.
		assertFailure {
			driver(runner).run(grid(SweepAxes(promptVariant = listOf("", " "))), outputRoot, mainClass)
		}.isInstanceOf<SweepGridException>().messageContains("The axis promptVariant repeats the value")
		assertFailure {
			driver(runner, jsonPlanProfiles).run(
				grid(SweepAxes(profile = listOf("planner"), toolMode = listOf("", " "))),
				outputRoot,
				mainClass,
				dryRun = true
			)
		}.isInstanceOf<SweepGridException>().messageContains("The axis toolMode repeats the value")
		assertThat(runner.launched).isEmpty()
	}

	@Test
	fun `resume finds a finished profile run by its run id`() {
		val grid = grid(SweepAxes(profile = listOf(QWEN), trafficSeed = listOf(3L)))
		val writing =
			SweepProcessRunner { request ->
				val runId = request.systemProperties.getValue(DispatcherRunConfig.PROP_RUN_ID)
				DefaultRunSnapshotStore(outputRoot).write(
					abortedSnapshot(
						runId,
						DispatcherArm.LLM_TOOL_CALLING,
						grid.axes
							.cells()
							.single()
							.runParameters(),
						RunEndCause.NATURAL_COMPLETION
					)
				)
				SweepProcessResult(exitCode = 0, timedOut = false)
			}
		driver(writing).run(grid, outputRoot, mainClass)
		val second = RecordingRunner()

		val summary = driver(second).run(grid, outputRoot, mainClass)

		assertThat(summary.skipped).isEqualTo(1)
		assertThat(second.launched).isEmpty()
	}

	// ── Grid file ─────────────────────────────────────────────────────────────

	@Test
	fun `a grid file names the profile and seed axes and the campaign and pooling marks`() {
		val file = outputRoot.resolve("grid.json")
		Files.writeString(
			file,
			"""{"campaign": true, "poolOverSeeds": true, "repeat": 1,
			   "axes": {"profile": ["$QWEN"], "llmSeed": [1, 2], "trafficSeed": [0, 7]}}"""
		)

		val grid = SweepGrid.load(file)

		assertThat(grid.campaign).isTrue()
		assertThat(grid.poolOverSeeds).isTrue()
		assertThat(grid.axes.cells()).hasSize(4)
	}

	@Test
	fun `a grid file without the new keys still parses as before`() {
		val file = outputRoot.resolve("grid.json")
		Files.writeString(
			file,
			"""{"endTimeSeconds": 600, "repeat": 10, "axes": {"example": ["shuntingLoop", "cervenyUjezd"]}}"""
		)

		val grid = SweepGrid.load(file)

		assertThat(grid.campaign).isFalse()
		assertThat(grid.poolOverSeeds).isFalse()
		assertThat(grid.axes.cells().map { it.slug }).containsExactly(
			"ex-shuntingLoop_m-default_t-default_p-0_h-3_a-3_it-default_pv-default",
			"ex-cervenyUjezd_m-default_t-default_p-0_h-3_a-3_it-default_pv-default"
		)
	}

	private companion object {
		const val QWEN = "qwen25-7b-instruct"
		const val THINKINGCAP = "thinkingcap-qwen-dispatcher"

		/** The Runs column of a Railway Outcomes row split on `|` (a leading empty part, then the columns). */
		const val RUNS_COLUMN = 14
	}
}
