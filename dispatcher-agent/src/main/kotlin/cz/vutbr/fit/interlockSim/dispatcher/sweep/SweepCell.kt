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

import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters

/**
 * One point of a [SweepGrid] — a complete parameter assignment, before the repeat index
 * (SP2c.24, Issue #847).
 *
 * @property example Registered console example name to run (`shuntingLoopAI`, `shuntingLoop`, …).
 * @property model Ollama model tag, or `null` to leave the executor default in place.
 * @property temperature Sampling temperature, or `null` to leave the executor default in place.
 * @property tickPeriodMs Minimum wall-clock spacing between driver cycles.
 * @property historyN Number of previous cycles rendered into each prompt; `0` disables the block.
 * @property maxActionsPerTick Per-cycle cap on non-NoOp actuator emissions.
 * @property inferenceTimeoutSeconds Per-cycle LLM inference deadline in seconds, or `null` to leave
 *   the model profile's deadline in place (Issue #1587; a run with no model records
 *   [RunParameters.LEGACY_INFERENCE_TIMEOUT_SECONDS]) — the grid says "unchanged", not "some particular value that happens to match today's
 *   default", exactly like [model]/[temperature] (Issue #893 iteration 2).
 * @property promptVariant Which DISPATCHER system-prompt revision this cell runs, or `null` to
 *   leave [cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig.promptVariant]'s own resolution
 *   (system property > committed file > [PromptVariant.DEFAULT]) in place — the same "unchanged,
 *   not coincidentally-equal" reasoning as [model]/[temperature]/[inferenceTimeoutSeconds]. This
 *   is the axis Task 11 (#834) exists to create: a prompt revision can only be judged by running
 *   both arms of the same grid, never by assertion.
 * @property profile Model profile id of Issue #1587 the child runs (`-Dinterlocksim.dispatcher.profile`), or `null`
 *   to let the model tag pick the profile. Kept raw here and in the run JSON; only [slug] sanitises it.
 * @property llmSeed LLM sampling seed (`-Dinterlocksim.dispatcher.samplingSeed`), or `null` for the run's default;
 *   used only by a cell whose effective tool mode is `JSON_PLAN` (Issue #1636, [SweepGridCheck]).
 * @property trafficSeed The example's traffic (generator) seed, passed as its fourth argument, or `null` for none
 *   (Issue #1636).
 * @property toolMode The tool mode the child runs (`-Dinterlocksim.dispatcher.toolMode`), or `null` for the profile's
 *   own (Issue #1631 item 5): a run axis, not a profile override, so the run keeps `profileMatch`.
 */
data class SweepCell(
	val example: String,
	val model: String?,
	val temperature: Double?,
	val tickPeriodMs: Long,
	val historyN: Int,
	val maxActionsPerTick: Int?,
	val inferenceTimeoutSeconds: Long? = null,
	val promptVariant: PromptVariant? = null,
	val profile: String? = null,
	val llmSeed: Long? = null,
	val trafficSeed: Long? = null,
	val toolMode: ToolMode? = null
) {
	/**
	 * Filename- and run-id-safe identifier for this cell.
	 *
	 * Deterministic by construction, because it *is* the resumption key: the driver decides
	 * whether a run already happened by looking for its id among the JSONs already written, and
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore] sanitises anything
	 * outside `[A-Za-z0-9._-]` when it builds the file name. Producing the sanitised form here
	 * means the id written into the JSON and the id embedded in the file name are the same string,
	 * so the scan cannot miss a match.
	 *
	 * The profile and the two seeds (Issue #1636) are appended only when set, so a cell without them keeps the run id
	 * it had before, and a resumed sweep still finds its finished runs; the tool mode (Issue #1631) likewise. Two different cells whose ids collide after
	 * sanitising are refused before the first run ([SweepGridCheck]).
	 */
	val slug: String
		get() =
			listOfNotNull(
				"ex-${sanitise(example)}",
				"m-${sanitise(model ?: "default")}",
				"t-${sanitise(temperature?.toString() ?: "default")}",
				"p-$tickPeriodMs",
				"h-$historyN",
				"a-${maxActionsPerTick ?: "default"}",
				"it-${inferenceTimeoutSeconds ?: "default"}",
				"pv-${promptVariant?.name ?: "default"}",
				profile?.let { "pr-${sanitise(it)}" },
				llmSeed?.let { "ls-$it" },
				trafficSeed?.let { "ts-$it" },
				toolMode?.let { "tm-${it.name}" }
			).joinToString("_")

	/** Deterministic run id for the [repeatIndex]-th repetition of this cell (1-based). */
	fun runId(repeatIndex: Int): String = "sweep-$slug-r%02d".format(repeatIndex)

	/**
	 * The `-D` properties a forked run needs to realise this cell.
	 *
	 * `model` and `temperature` are omitted when `null` so the child keeps whatever
	 * [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig] defaults to — the grid
	 * says "unchanged", not "some particular value that happens to match today's default".
	 */
	fun systemProperties(
		runId: String,
		runsRoot: String
	): Map<String, String> =
		buildMap {
			model?.let { put(DispatcherRunConfig.PROP_MODEL, it) }
			temperature?.let { put(DispatcherRunConfig.PROP_TEMPERATURE, it.toString()) }
			put(DispatcherRunConfig.PROP_TICK_PERIOD_MS, tickPeriodMs.toString())
			put(DispatcherRunConfig.PROP_HISTORY_N, historyN.toString())
			maxActionsPerTick?.let { put(DispatcherRunConfig.PROP_MAX_ACTIONS_PER_TICK, it.toString()) }
			put(DispatcherRunConfig.PROP_RUN_ID, runId)
			put(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot)
			inferenceTimeoutSeconds?.let { put(DispatcherRunConfig.PROP_INFERENCE_TIMEOUT_SECONDS, it.toString()) }
			promptVariant?.let { put(DispatcherRunConfig.PROP_PROMPT_VARIANT, it.name) }
			profile?.let { put(DispatcherModelProfiles.PROP_PROFILE, it) }
			llmSeed?.let { put(DispatcherRunConfig.PROP_SAMPLING_SEED, it.toString()) }
			toolMode?.let { put(DispatcherModelProfiles.PROP_TOOL_MODE, it.name) }
		}

	/**
	 * The declared profile a forked LLM child of this cell resolves from exactly this cell's `-D` flags over
	 * [profiles] (Issue #1587), or `null` when it resolves none (the child then does not start).
	 */
	fun resolvedProfile(profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped): DispatcherModelProfile? =
		profileResolution(profiles).getOrNull()

	/** [resolvedProfile] with the reason a profile does not resolve (the child's own start failure). */
	fun profileResolution(
		profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped
	): Result<DispatcherModelProfile> {
		val cellFlags = systemProperties(runId = "", runsRoot = "")
		return runCatching { profiles.resolve(OllamaExecutorConfig.default().modelName, cellFlags::get) }
	}

	/**
	 * The profile keys this cell overrides (Issue #1636): the keys the child records as `profileOverrides`, sorted;
	 * empty for a cell that names no profile or whose profile does not resolve.
	 */
	fun profileOverrides(profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped): List<String> =
		if (profile == null) emptyList() else resolvedProfile(profiles)?.overrides.orEmpty()

	/**
	 * The arm a run of this cell will record itself under.
	 *
	 * Mirrors what the example factories declare, and is needed before the run exists so that a
	 * timed-out or crashed run can still be written into the right arm directory — a failed run
	 * that vanished from the arm it belongs to would quietly improve that arm's measured rate.
	 *
	 * The examples that wire no dispatcher at all ([DISPATCHER_FREE_EXAMPLES]) map to
	 * [DispatcherArm.NO_DISPATCHER], the arm their completed runs are recorded under (Issue #676);
	 * under `RULE_BASED` an aborted one would add a failing run to that arm's gate counts.
	 * `SweepCellArmAgreementTest` (`:desktop-ui`) holds this mapping against the wiring of every
	 * registered example.
	 */
	val arm: DispatcherArm
		get() =
			when {
				example.endsWith("AI") -> DispatcherArm.LLM_TOOL_CALLING
				example in DISPATCHER_FREE_EXAMPLES -> DispatcherArm.NO_DISPATCHER
				else -> DispatcherArm.RULE_BASED
			}

	/**
	 * [RunParameters] as they will be recorded, used for the abort snapshot of a killed run.
	 *
	 * Must agree field-for-field with whatever the live recording path (the DI-built rule-based
	 * `RunParameters`, or the LLM arm's `llmRunParameters`) produces for an equivalent
	 * [DispatcherRunConfig] — otherwise an aborted run of this cell groups into a different
	 * report cell than its completed siblings, corrupting [RunReportAggregator]'s per-cell stats.
	 *
	 * ## How each arm resolves an omitted axis
	 *
	 * The rule-based arm records the empty-string sentinel for [model] and [promptVariant] and
	 * `0.0` for [temperature] whatever the cell pins — it never assembles a prompt or contacts Ollama,
	 * so those axes are not part of its identity, and the live recorder (`ruleBasedRunParameters`)
	 * ignores them too. The same holds for a dispatcher-free cell (Issue #676). [inferenceTimeoutSeconds] still mirrors [systemProperties]'s `null`
	 * handling (`null` means "leave the default in place"), so the recorded value is
	 * [RunParameters.LEGACY_INFERENCE_TIMEOUT_SECONDS], not `null` (the field is non-nullable on [RunParameters]).
	 *
	 * The LLM arm resolves its declared model profile exactly as the forked child does (Issue #1587):
	 * [DispatcherModelProfiles.resolve] over this cell's own `-D` flags ([systemProperties]), so an
	 * **omitted** [model]/[temperature]/[promptVariant]/[inferenceTimeoutSeconds] records the profile's
	 * value the child actually ran with (e.g. the committed `REVISED` prompt and `qwen2.5:7b-instruct`
	 * model), not a hardcoded `""`/`0.0`/[PromptVariant.DEFAULT]. A cell whose model has no shipped profile does not
	 * start in the child; its abort snapshot records the cell's own values over [OllamaExecutorConfig.default] and the
	 * file tier, as before #1587.
	 *
	 * The `fromProperties` call is made with its system-property tier disabled
	 * (`properties = { null }`). This snapshot is recorded by the **parent** sweep driver, but a
	 * completed run of the same cell is recorded by the **forked child**, which inherits no parent
	 * `-D` flags — so for an omitted axis the child's own `fromProperties` resolves file > code.
	 * Matching the child requires this snapshot to do the same; reading `System.getProperty`
	 * here would let a parent launched with `-Dinterlocksim.dispatcher.*` diverge from its own
	 * completed children — the exact mis-grouping finding #7 exists to prevent. Review finding #7
	 * (Issue #834): the previous `model ?: ""` / `temperature ?: 0.0` / `promptVariant ?:
	 * PromptVariant.DEFAULT` only agreed with the live path on the one configuration where the
	 * file's committed values happened to equal the code constants — an omitted-axis LLM run that
	 * aborted would have grouped into a spurious Parameter Sweep cell, splitting its failure out
	 * of the real cell and inflating that cell's apparent passing rate.
	 *
	 * ## Which cells have no prompt at all
	 *
	 * The empty-string sentinel belongs to the rule-based arm, and [arm] is what decides that — not
	 * `model == null`, which Task 4 (#834) used as a stand-in before this axis existed. The two
	 * disagree in both directions and each disagreement misfiles a run: a rule-based cell that
	 * *does* pin a model (harmless — the rule-based arm never contacts Ollama, but a grid may still
	 * hold the axis fixed) would be recorded as having used a prompt it never assembled, and an LLM
	 * cell that leaves `model` at the executor default would be recorded as having used no prompt
	 * at all and grouped with the rule-based rows. [arm] is derived from the same `example` name the
	 * run's recorder is armed from, so this abort snapshot and the live recording can never
	 * disagree about which arm a run belongs to.
	 */
	fun runParameters(profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped): RunParameters {
		// Resolve the file-tier DispatcherRunConfig once for BOTH arms (Issue #1058 review round:
		// the breaker knobs have no grid axis, so even the rule-based arm records the values the
		// forked child's own DispatcherRunConfig resolves — matching what the live recording path
		// copies from that config, for any future committed default).
		//
		// The system-property tier is deliberately skipped here: this abort snapshot is recorded by
		// the *parent* sweep driver, but a completed run of the same cell is recorded by the *forked
		// child*, which receives only this cell's -D flags (ProcessBuilder passes no parent -D
		// inheritance — AiSweepDriver builds the java command from exactly systemProperties()). For
		// an omitted axis the child has no -D flag, so its own fromProperties() resolves file > code.
		// Reading System.getProperty here would let a parent launched with
		// -Dinterlocksim.dispatcher.* diverge from its own completed children — the exact
		// mis-grouping finding #7 exists to prevent. fromProperties(properties = { null }) resolves
		// file > code, matching the child for an omitted axis regardless of parent -D.
		val runConfigDefault = DispatcherRunConfig.fromProperties(properties = { null })
		// The rule-based arm never assembles a prompt or contacts Ollama, so its omitted axes are
		// the empty/zero sentinel, never the file-tier LLM values.
		// A dispatcher-free run is recorded by the same DI-built rule-based recorder (Issue #676).
		if (arm == DispatcherArm.RULE_BASED || !arm.hasDispatcher) {
			return RunParameters(
				tickPeriodMs = tickPeriodMs,
				historyN = historyN,
				temperature = 0.0,
				maxActionsPerTick = maxActionsPerTick ?: DispatcherRunConfig.DEFAULT_MAX_ACTIONS_PER_TICK,
				model = "",
				seed = null,
				inferenceTimeoutSeconds = inferenceTimeoutSeconds ?: RunParameters.LEGACY_INFERENCE_TIMEOUT_SECONDS,
				promptVariant = "",
				// The breaker knobs have no grid axis, so the rule-based arm records the same
				// file-tier values the live recording path copies from the forked child's own
				// DispatcherRunConfig (Issue #1058 review round) — a code constant would agree
				// only while the committed file pins no breaker default, and the first committed
				// default would silently split aborted runs out of their report cell.
				circuitBreakerFailureThreshold = runConfigDefault.circuitBreakerFailureThreshold,
				circuitBreakerCooldownSeconds = runConfigDefault.circuitBreakerCooldownSeconds
			)
		}
		// LLM arm (Issue #1587): the forked child resolves its declared model profile from exactly this cell's -D
		// flags (systemProperties) over the shipped profiles, so this snapshot resolves the same profile the same way.
		// A cell whose model has no shipped profile does not start in the child; its abort snapshot then records the
		// cell's own values over the executor defaults.
		val executorDefault = OllamaExecutorConfig.default()
		val profile = resolvedProfile(profiles)
		return RunParameters(
			tickPeriodMs = tickPeriodMs,
			historyN = historyN,
			temperature = profile?.temperature?.toDouble() ?: temperature ?: executorDefault.temperature.toDouble(),
			maxActionsPerTick =
				profile?.maxActionsPerTick ?: maxActionsPerTick ?: DispatcherRunConfig.DEFAULT_MAX_ACTIONS_PER_TICK,
			model = profile?.derivedTag ?: model ?: executorDefault.modelName,
			// Issue #1636: the live path records the sampling seed in the JSON-plan mode only (Issue #1632).
			seed = (llmSeed ?: runConfigDefault.samplingSeed).takeIf { profile?.toolMode == ToolMode.JSON_PLAN },
			inferenceTimeoutSeconds =
				profile?.inferenceTimeoutSeconds ?: inferenceTimeoutSeconds ?: runConfigDefault.inferenceTimeoutSeconds,
			promptVariant = (profile?.promptVariant ?: promptVariant ?: runConfigDefault.promptVariant).name,
			// No breaker axis exists on the grid (Issue #1058): both knobs come from the profile.
			circuitBreakerFailureThreshold =
				profile?.circuitBreakerFailureThreshold ?: runConfigDefault.circuitBreakerFailureThreshold,
			circuitBreakerCooldownSeconds =
				profile?.circuitBreakerCooldownSeconds ?: runConfigDefault.circuitBreakerCooldownSeconds
		)
	}

	private fun sanitise(raw: String): String = raw.replace(Regex("[^A-Za-z0-9.-]"), "-")
}

/**
 * One scheduled run: a [SweepCell] plus which repetition of it this is.
 *
 * @property cell The parameter assignment.
 * @property repeatIndex 1-based repetition number within [cell].
 * @property endTimeSeconds Simulated end time passed to the example.
 */
data class SweepRun(
	val cell: SweepCell,
	val repeatIndex: Int,
	val endTimeSeconds: Long
) {
	/** Deterministic, resumption-safe identifier for this run. */
	val runId: String get() = cell.runId(repeatIndex)
}

/**
 * Registered examples whose main process admits its own trains with no dispatcher wired, so their
 * runs record [DispatcherArm.NO_DISPATCHER] (Issue #676, Goal 6 SP5).
 */
private val DISPATCHER_FREE_EXAMPLES: Set<String> = setOf(ExampleNames.MULTI_TRAIN_LOOP, ExampleNames.THREE_TRAIN_LOOP)

/**
 * Registered examples that take a traffic seed as their fourth argument (Issue #1636; ruling of the
 * traffic-simulation-expert): the vyhybna and Červený Újezd loops, rule-based and LLM arm alike, and the Praha
 * examples (the level-16 examples of #1489 included: they read the seed like the peak ones). The `*Sync` twins and
 * the dispatcher-free loops take none. `TrafficSeedExamplesAgreementTest` (`:desktop-ui`) holds this set against the
 * wiring of every registered example.
 */
val TRAFFIC_SEED_EXAMPLES: Set<String> =
	setOf(
		ExampleNames.SHUNTING_LOOP,
		ExampleNames.SHUNTING_LOOP_AI,
		ExampleNames.CERVENY_UJEZD,
		ExampleNames.CERVENY_UJEZD_AI,
		ExampleNames.PRAHA_HLAVNI_NADRAZI,
		ExampleNames.PRAHA_HLAVNI_NADRAZI_AI,
		ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
		ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI,
		ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
		ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI,
		ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
		ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
	)
