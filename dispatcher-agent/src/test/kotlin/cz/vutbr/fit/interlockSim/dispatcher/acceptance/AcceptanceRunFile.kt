/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialNetwork
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Which cells of the grid an item runs in (Issue #1631 run plan). */
enum class CellScope {
	/** Only the base cell of each profile (its [AcceptanceRunFile.baseToolMode]). */
	BASE,

	/** Every cell of the grid. */
	ALL,

	/** No cell. */
	NONE
}

/** One cell of the acceptance grid: a recorded profile id of #1587 and a tool mode (Issue #1631 item 5). */
@Serializable
data class AcceptanceCell(
	val profile: String,
	val toolMode: ToolMode
) {
	/** The cell's folder name under `build/acceptance/<profile>/` and its id in the result file. */
	val id: String get() = "$profile/${toolMode.name}"

	/** The cell's profile, run in [toolMode] as the `-D` tool-mode axis runs it (no override). */
	fun profile(profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped): DispatcherModelProfile =
		checkNotNull(profiles.byId(profile)) { "Cell $id: '$profile' names no shipped model profile" }
			.copy(toolMode = toolMode)
}

/** The item plan of the run file: which cells each item runs in. */
@Serializable
data class ItemPlan(
	val l1: CellScope = CellScope.BASE,
	val l2: CellScope = CellScope.BASE,
	val l3: CellScope = CellScope.BASE,
	val perf: CellScope = CellScope.ALL,
	val wired: CellScope = CellScope.BASE
)

/**
 * The run file of the acceptance test (Issue #1631): the grid, the item plan and the seed list, written before the
 * first run. It names profile ids, never a sampling value: the strict reader refuses any key it does not know, so a
 * `temperature`, `top_p`, `top_k` or `num_ctx` key does not load (a sampling point is a profile of #1587, and
 * `num_ctx` 16,384 / 32,768 are two profiles). The harness copies the file into its output folder at the first start
 * and refuses to resume with a different one: the seed list is not changed after an outcome is seen.
 *
 * @property profiles the recorded profile ids of #1587 (the profile axis)
 * @property toolModes the tool modes (the transport axis; `JSON_PLAN` optional, so a run without it is valid)
 * @property baseToolMode the tool mode of the base cells: the [CellScope.BASE] items run on it in each profile, so
 *   each model's result file has its own base cell (the Order 10 replan names the mode)
 * @property corpora the examples whose corpus L1 to L3 read (`cervenyUjezdAI`, `prahaHlavniNadraziAI`)
 * @property tools the V2 tools whose sets run (all eight by default; a subset only for the CI self-check)
 * @property trialsPerTool trials per tool set ([AcceptanceRules.TRIALS_PER_TOOL]; fewer only for the CI self-check)
 * @property l3Cycles cycles of the L3 set
 * @property perfCycles cycles of the item 6/7 run of each cell (at least [AcceptanceRules.MIN_PERF_CYCLES])
 * @property samplingSeeds the sampling seeds of the JSON-plan trials and wired runs, used in turn
 * @property trafficSeeds the traffic seeds of the wired runs
 * @property wiredRepeat wired runs per cell and traffic seed
 * @property wiredEndTimeSeconds the simulated length of a wired run
 * @property wiredPerRunTimeoutSeconds the wall bound of a wired run
 */
@Serializable
data class AcceptanceRunFile(
	val profiles: List<String>,
	val toolModes: List<ToolMode>,
	val baseToolMode: ToolMode,
	val corpora: List<String> = TrialNetwork.entries.map { it.example },
	val tools: List<String> = ToolSurface.V2.toolNames,
	val items: ItemPlan = ItemPlan(),
	val trialsPerTool: Int = AcceptanceRules.TRIALS_PER_TOOL,
	val l3Cycles: Int = AcceptanceRules.TRIALS_PER_TOOL,
	val perfCycles: Int = AcceptanceRules.MIN_PERF_CYCLES,
	val samplingSeeds: List<Long> = listOf(DEFAULT_SAMPLING_SEED),
	val trafficSeeds: List<Long> = listOf(0L),
	val wiredRepeat: Int = AcceptanceRules.WIRED_RUNS,
	val wiredEndTimeSeconds: Long = DEFAULT_WIRED_END_TIME_SECONDS,
	val wiredPerRunTimeoutSeconds: Long = DEFAULT_WIRED_TIMEOUT_SECONDS
) {
	/** Every cell of the grid: profile × tool mode. */
	val cells: List<AcceptanceCell> get() = profiles.flatMap { p -> toolModes.map { AcceptanceCell(p, it) } }

	/** The cells [scope] runs. */
	fun cellsOf(scope: CellScope): List<AcceptanceCell> =
		when (scope) {
			CellScope.BASE -> profiles.map { AcceptanceCell(it, baseToolMode) }
			CellScope.ALL -> cells
			CellScope.NONE -> emptyList()
		}

	/**
	 * Checks the file against the shipped [profiles] before anything runs; each refusal names its reason.
	 *
	 * @throws IllegalArgumentException with the first refusal
	 */
	fun check(profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped) {
		require(this.profiles.isNotEmpty() && toolModes.isNotEmpty()) { "The run file names no profile or no tool mode" }
		this.profiles.forEach { id ->
			require(profiles.byId(id) != null) {
				"Profile '$id' names no shipped model profile (shipped: ${profiles.profiles.keys})"
			}
		}
		cells.forEach { cell ->
			val loaded = runCatching { cell.profile(profiles) }
			require(loaded.isSuccess) { "Cell ${cell.id} does not load: ${loaded.exceptionOrNull()?.message}" }
			// V1 is frozen: the acceptance test runs on the V2 surface only (agent-architect, agreed).
			require(loaded.getOrThrow().promptVariant.toolSurface == ToolSurface.V2) {
				"Cell ${cell.id} runs the prompt variant ${loaded.getOrThrow().promptVariant} of the V1 surface; the " +
					"acceptance test runs on V2 only"
			}
		}
		require(baseToolMode in toolModes) { "The base tool mode $baseToolMode is not a tool mode of the grid" }
		corpora.forEach { example ->
			require(TrialNetwork.entries.any { it.example == example }) { "No corpus for '$example'" }
		}
		require(
			tools.all {
				it in ToolSurface.V2.toolNames
			}
		) { "Tools outside the V2 surface: ${tools - ToolSurface.V2.toolNames}" }
		require(trialsPerTool in 1..AcceptanceRules.TRIALS_PER_TOOL) { "trialsPerTool must be 1..20, was $trialsPerTool" }
		require(l3Cycles >= 1) { "l3Cycles must be at least 1" }
		require(perfCycles >= AcceptanceRules.MIN_PERF_CYCLES) {
			"perfCycles must be at least ${AcceptanceRules.MIN_PERF_CYCLES} (item 7), was $perfCycles"
		}
		require(samplingSeeds.isNotEmpty() && trafficSeeds.isNotEmpty()) { "The seed lists must not be empty" }
		require(wiredRepeat >= 1) { "wiredRepeat must be at least 1" }
	}

	companion object {
		/** The run file is read strictly: an unknown key (a sampling value) does not load. */
		val json: Json =
			Json {
				ignoreUnknownKeys = false
				prettyPrint = true
				encodeDefaults = true
			}

		const val DEFAULT_SAMPLING_SEED: Long = 42L
		const val DEFAULT_WIRED_END_TIME_SECONDS: Long = 600L
		const val DEFAULT_WIRED_TIMEOUT_SECONDS: Long = 1800L

		fun parse(text: String): AcceptanceRunFile = json.decodeFromString(serializer(), text)
	}
}

/**
 * The run plan the harness prints and records before the first trial (Issue #1631): the planned model cycles and
 * calls per cell and item, and an estimated wall time from the profile's expected p95 cycle latency.
 */
@Serializable
data class RunPlan(
	val lines: List<Line>,
	val plannedCycles: Int,
	val plannedCalls: Int,
	/** `null` when a planned cell's profile has no expected p95 cycle latency. */
	val estimatedWallSeconds: Long?,
	val wiredRuns: Int,
	val wiredWallBoundSeconds: Long
) {
	@Serializable
	data class Line(
		val cell: String,
		val item: String,
		val cycles: Int,
		val calls: Int
	)

	/** The plan as the lines the harness prints. */
	fun render(): String =
		buildString {
			appendLine("Acceptance run plan (Issue #1631):")
			lines.forEach { appendLine("  ${it.cell} ${it.item}: ${it.cycles} cycles, at most ${it.calls} calls") }
			appendLine(
				"  total: $plannedCycles cycles, at most $plannedCalls calls (per planned cycle; a cycle that ends " +
					"without success is followed by another at its tick); estimated wall " +
					(estimatedWallSeconds?.let { "$it s (profile p95)" } ?: "unknown (a profile has no expected p95)")
			)
			append("  wired: $wiredRuns aiSweep runs, at most $wiredWallBoundSeconds s")
		}

	companion object {
		/**
		 * The adapter's retries of a failed inference per cycle: `KoogAgentPlanAdapter` retries a plain failure of a
		 * cycle exactly once.
		 */
		const val ADAPTER_RETRIES: Int = 1

		/**
		 * The plan of [run]. The call bound of a cycle is its attempts (`1 + ` [ADAPTER_RETRIES]) times its model calls
		 * per attempt: in a tool-calling mode at most the profile's `maxAgentIterations` (Koog's node-iteration cap, at
		 * most one model call per iteration; repeated `no_op` or denied calls do not end the loop earlier), in the
		 * JSON-plan mode one. `maxActionsPerTick` caps accepted actions, not model requests, so it bounds nothing here.
		 */
		fun of(
			run: AcceptanceRunFile,
			profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped
		): RunPlan {
			val lines = mutableListOf<Line>()
			var wall = 0.0
			var unknownWall = false

			fun add(
				cell: AcceptanceCell,
				item: String,
				cycles: Int
			) {
				val profile = cell.profile(profiles)
				val perAttempt = if (cell.toolMode == ToolMode.JSON_PLAN) 1 else profile.maxAgentIterations
				val perCycle = (1 + ADAPTER_RETRIES) * perAttempt
				lines += Line(cell.id, item, cycles, cycles * perCycle)
				profile.expectedP95CycleLatencySeconds?.let { wall += it * cycles } ?: run { unknownWall = true }
			}
			val trials = run.corpora.size * run.tools.size * run.trialsPerTool
			run.cellsOf(run.items.l1).forEach { add(it, "L1", trials) }
			// An L2 trial in the JSON-plan mode answers the next cycle: one model cycle per trial in both modes.
			run.cellsOf(run.items.l2).forEach { add(it, "L2", run.corpora.size * run.trialsPerTool) }
			run.cellsOf(run.items.l3).forEach { add(it, "L3", run.corpora.size * run.l3Cycles) }
			run.cellsOf(run.items.perf).forEach { add(it, "6-7", ModelAcceptanceHarness.perfCyclesOf(run, it)) }
			// The wired grid of each cell as aiSweep expands it: traffic seeds, sampling seeds (JSON_PLAN) and repeats.
			val wiredRuns = run.cellsOf(run.items.wired).sumOf { WiredRuns.gridOf(run, it).expand().size }
			return RunPlan(
				lines,
				lines.sumOf { it.cycles },
				lines.sumOf { it.calls },
				if (unknownWall) null else wall.toLong(),
				wiredRuns,
				wiredRuns * run.wiredPerRunTimeoutSeconds
			)
		}
	}
}
