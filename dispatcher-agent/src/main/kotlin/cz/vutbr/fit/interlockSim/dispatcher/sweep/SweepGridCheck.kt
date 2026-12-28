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

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm

/**
 * The checks a grid passes before its first run, a dry run included (Issue #1636). Each refusal has its own English
 * message naming the cell's run id:
 *
 * - a cell names both a profile and a model (agent-architect, decided), a profile id that names no profile, or a
 *   profile that does not load with the cell's own values (the child would not start);
 * - a cell sets `llmSeed` but its effective tool mode, resolved from the cell's own `-D` flags as the child resolves
 *   it, is not `JSON_PLAN` (R8, Issue #1632; the tool-mode axis belongs to #1631);
 * - a cell sets `trafficSeed` on an example outside [TRAFFIC_SEED_EXAMPLES];
 * - a cell sets a `toolMode` (Issue #1631) on an example without an LLM dispatcher, or one its profile does not load
 *   with (the child would run another mode);
 * - a [SweepGrid.campaign] grid has a profile cell that overrides a profile-owned value; the one sanctioned override
 *   is the prompt variant on the default profile (R47);
 * - two different cells share one run id after sanitising;
 * - an axis lists one value twice (identical cells with the same run ids), read the way [SweepGrid.cells] reads
 *   the values: a prompt variant by its parsed name (so `V2` and `v2` are one value), and a `toolMode` or
 *   `promptVariant` blank as the unset value, not as a distinct blank spelling.
 *
 * A rule-based or dispatcher-free cell ignores `llmSeed` and `profile` ([SweepAxes.cells]), so neither is refused
 * there.
 */
object SweepGridCheck {
	/** The prompt-variant key of [cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile.overrides]. */
	private const val PROMPT_VARIANT_KEY = "promptVariant"

	/**
	 * @throws SweepGridException with the first refusal's message
	 */
	fun check(
		grid: SweepGrid,
		profiles: DispatcherModelProfiles
	) {
		repeatedAxisValue(grid.axes)?.let { throw SweepGridException(it) }
		val cells = grid.axes.cells()
		cells.firstNotNullOfOrNull { refusal(it, grid.campaign, profiles) }?.let { throw SweepGridException(it) }
		collision(cells)?.let { throw SweepGridException(it) }
	}

	private fun refusal(
		cell: SweepCell,
		campaign: Boolean,
		profiles: DispatcherModelProfiles
	): String? {
		val id = cell.slug
		val profile = cell.profile
		return when {
			profile != null && cell.model != null -> {
				"Cell $id names both the profile '$profile' and the model '${cell.model}'; a cell names one of them"
			}

			profile != null && profiles.byId(profile) == null -> {
				"Cell $id: profile '$profile' names no shipped model profile (shipped: ${profiles.profiles.keys})"
			}

			profile != null && cell.arm == DispatcherArm.LLM_TOOL_CALLING && cell.profileResolution(profiles).isFailure -> {
				"Cell $id: profile '$profile' does not load with the cell's values: " +
					"${cell.profileResolution(profiles).exceptionOrNull()?.message}"
			}

			cell.toolMode != null && cell.arm != DispatcherArm.LLM_TOOL_CALLING -> {
				"Cell $id sets toolMode=${cell.toolMode} but the example '${cell.example}' has no LLM dispatcher and " +
					"takes no tool mode"
			}

			cell.toolMode != null && effectiveToolMode(cell, profiles) != cell.toolMode -> {
				"Cell $id: its profile does not load with tool mode ${cell.toolMode} (it would run " +
					"${effectiveToolMode(cell, profiles) ?: "no profile"}); ${ToolMode.JSON_PLAN} needs the V2 prompt variant"
			}

			cell.llmSeed != null && effectiveToolMode(cell, profiles) != ToolMode.JSON_PLAN -> {
				"Cell $id sets llmSeed=${cell.llmSeed} but its tool mode is " +
					"${effectiveToolMode(cell, profiles) ?: "unresolved"}; the sampling seed works only in ${ToolMode.JSON_PLAN}"
			}

			cell.trafficSeed != null && cell.example !in TRAFFIC_SEED_EXAMPLES -> {
				"Cell $id sets trafficSeed=${cell.trafficSeed} but the example '${cell.example}' takes no traffic seed " +
					"(examples with one: ${TRAFFIC_SEED_EXAMPLES.sorted()})"
			}

			campaign && profile != null -> {
				campaignOverrideRefusal(cell, profile, profiles)
			}

			else -> {
				null
			}
		}
	}

	private fun effectiveToolMode(
		cell: SweepCell,
		profiles: DispatcherModelProfiles
	): ToolMode? = if (cell.arm == DispatcherArm.LLM_TOOL_CALLING) cell.resolvedProfile(profiles)?.toolMode else null

	private fun campaignOverrideRefusal(
		cell: SweepCell,
		profile: String,
		profiles: DispatcherModelProfiles
	): String? {
		val defaultProfile = profiles.byTag(OllamaExecutorConfig.default().modelName)?.id
		val forbidden =
			cell.profileOverrides(profiles).filterNot { it == PROMPT_VARIANT_KEY && profile == defaultProfile }
		return if (forbidden.isEmpty()) {
			null
		} else {
			"Cell ${cell.slug} overrides the profile '$profile' (${forbidden.joinToString()}) in a campaign grid; " +
				"a campaign runs its profiles unchanged"
		}
	}

	/** The refusal of the first axis that lists one value twice, which would give identical cells and run ids. */
	private fun repeatedAxisValue(axes: SweepAxes): String? =
		listOf(
			"example" to axes.example,
			"model" to axes.model,
			"temperature" to axes.temperature,
			"tickPeriodMs" to axes.tickPeriodMs,
			"historyN" to axes.historyN,
			"maxActionsPerTick" to axes.maxActionsPerTick,
			"inferenceTimeoutSeconds" to axes.inferenceTimeoutSeconds,
			"promptVariant" to axes.promptVariant.map { PromptVariant.parse(it)?.name ?: "" },
			"profile" to axes.profile,
			"llmSeed" to axes.llmSeed,
			"trafficSeed" to axes.trafficSeed,
			"toolMode" to axes.toolMode.map { raw -> ToolMode.entries.firstOrNull { mode -> mode.name == raw }?.name ?: "" }
		).firstNotNullOfOrNull { (name, values) ->
			values
				.groupingBy { it }
				.eachCount()
				.entries
				.firstOrNull { it.value > 1 }
				?.let { (value, _) ->
					"The axis $name repeats the value $value; a repeated value gives identical cells with the same run ids"
				}
		}

	private fun collision(cells: List<SweepCell>): String? =
		cells
			.distinct()
			.groupBy { it.slug }
			.entries
			.firstOrNull { it.value.size > 1 }
			?.let { (slug, colliding) ->
				"Cells collide on the run id $slug after sanitising: ${colliding.joinToString(" / ")}; rename one of them"
			}
}
