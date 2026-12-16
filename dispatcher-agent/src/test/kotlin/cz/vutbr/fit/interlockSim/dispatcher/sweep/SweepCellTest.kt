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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.di.ruleBasedRunParameters
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Unit tests for [SweepCell.runParameters] (Issue #834, SP2c.11).
 *
 * The property under test is agreement: [SweepCell.runParameters] is used for a killed/aborted
 * run's snapshot, and the live recording path is used for one that finishes naturally. If the two
 * ever produced different [RunParameters] for the same cell,
 * [cz.vutbr.fit.interlockSim.dispatcher.planner.RunReportAggregator.appendParameterSweep],
 * which groups runs by `ParameterSweepCellKey` (the parameters and the example, Issue #1333, and
 * the recorded model profile, Issue #1587), would
 * split a single grid cell's runs into two report rows, silently
 * halving each row's sample size.
 *
 * @since Issue #834 (SP2c.11 — inferenceTimeoutSeconds/promptVariant threading)
 */
@DisplayName("SP2c.11 — SweepCell.runParameters(): agreement with the live rule-based path (#834)")
class SweepCellTest {
	private fun llmCell(promptVariant: PromptVariant? = null): SweepCell =
		SweepCell(
			example = "shuntingLoopAI",
			model = "qwen2.5:7b-instruct",
			temperature = 0.5,
			tickPeriodMs = 250L,
			historyN = 5,
			maxActionsPerTick = 2,
			inferenceTimeoutSeconds = 90L,
			promptVariant = promptVariant
		)

	private fun ruleBasedCell(inferenceTimeoutSeconds: Long? = null): SweepCell =
		SweepCell(
			example = "shuntingLoop",
			model = null,
			temperature = null,
			tickPeriodMs = 250L,
			historyN = 5,
			maxActionsPerTick = 2,
			inferenceTimeoutSeconds = inferenceTimeoutSeconds
		)

	/**
	 * kotlin-tech-lead Phase 4 F6: a cell whose model has no shipped profile does not start in the child, so its abort
	 * snapshot records the cell's values over the executor defaults, never a hardcoded `0.0` temperature.
	 */
	@Test
	@DisplayName("an LLM cell whose model has no shipped profile records its values over the executor defaults")
	fun unprofiledModelFallsBackToTheExecutorDefaults() {
		val unprofiled = llmCell().copy(model = "no-such-model:1", temperature = null)

		val params = unprofiled.runParameters()

		assertThat(params.model).isEqualTo("no-such-model:1")
		assertThat(params.temperature).isEqualTo(OllamaExecutorConfig.default().temperature.toDouble())
		assertThat(params.maxActionsPerTick).isEqualTo(2)
	}

	/**
	 * Issue #676 fix round 2: [SweepCell.arm] is the arm of an aborted run's snapshot, so it must be
	 * the arm the completed runs of the cell record -- `multiTrainLoop` and `threeTrainLoop` wire no
	 * dispatcher and are recorded under NO_DISPATCHER. `:desktop-ui`'s `SweepCellArmAgreementTest`
	 * checks this mapping against every registered example.
	 */
	@Test
	@DisplayName("a dispatcher-free example maps to the NO_DISPATCHER arm, with the rule-based parameters")
	fun dispatcherFreeExamplesHaveTheirArm() {
		for (example in listOf(ExampleNames.MULTI_TRAIN_LOOP, ExampleNames.THREE_TRAIN_LOOP)) {
			val cell = ruleBasedCell().copy(example = example)

			assertThat(cell.arm, example).isEqualTo(DispatcherArm.NO_DISPATCHER)
			// Its live recorder is the DI-built rule-based one, so the abort snapshot uses the same parameters.
			assertThat(cell.runParameters(), example).isEqualTo(ruleBasedCell().runParameters())
		}
		assertThat(ruleBasedCell().copy(example = ExampleNames.CERVENY_UJEZD).arm).isEqualTo(DispatcherArm.RULE_BASED)
		assertThat(ruleBasedCell().arm).isEqualTo(DispatcherArm.RULE_BASED)
		assertThat(llmCell().arm).isEqualTo(DispatcherArm.LLM_TOOL_CALLING)
	}

	@Test
	@DisplayName("a null inferenceTimeoutSeconds records KoogAgentPlanAdapter's own default, not null")
	fun nullInferenceTimeoutRecordsTheAdapterDefault() {
		val params = ruleBasedCell(inferenceTimeoutSeconds = null).runParameters()

		assertThat(params.inferenceTimeoutSeconds).isEqualTo(KoogAgentPlanAdapter.DEFAULT_TIMEOUT_SECONDS)
	}

	@Test
	@DisplayName("a non-null inferenceTimeoutSeconds is recorded as-is")
	fun explicitInferenceTimeoutIsRecorded() {
		val params = ruleBasedCell(inferenceTimeoutSeconds = 90L).runParameters()

		assertThat(params.inferenceTimeoutSeconds).isEqualTo(90L)
	}

	/**
	 * The `""` sentinel means "this run assembled no prompt at all", and Task 11 (#834) moved
	 * that decision off `model == null` and onto [SweepCell.arm] — the same signal the live
	 * recorder is armed from. A rule-based cell that happens to pin a model must still record
	 * the no-prompt sentinel, which is exactly what the old stand-in got wrong.
	 */
	@Test
	@DisplayName("a rule-based cell records promptVariant as \"\", even when it pins a model")
	fun ruleBasedCellRecordsEmptyPromptVariant() {
		assertThat(ruleBasedCell().runParameters().promptVariant).isEqualTo("")
		assertThat(ruleBasedCell().runParameters().model).isEqualTo("")

		val ruleBasedWithModel =
			SweepCell(
				example = "shuntingLoop",
				model = "qwen2.5:7b-instruct",
				temperature = null,
				tickPeriodMs = 250L,
				historyN = 5,
				maxActionsPerTick = 2
			)

		assertThat(ruleBasedWithModel.runParameters().promptVariant).isEqualTo("")
	}

	/**
	 * An LLM cell that names no variant resolves [DispatcherRunConfig.promptVariant] through the
	 * same file-tier resolution the live path uses (`DispatcherRunConfig.fromProperties()`, which
	 * reads the committed `dispatcher-defaults.properties`), so the recorded value is the variant
	 * the forked child actually ran with — not a hardcoded [PromptVariant.DEFAULT] that the committed
	 * file has since diverged from (review finding #7, Issue #834). The shipped default is `REVISED`,
	 * so this asserts agreement with the live resolution rather than pinning a constant that would
	 * break the moment the file's committed default changes.
	 */
	@Test
	@DisplayName("an LLM cell with no variant records the file-tier-resolved variant, not a hardcoded constant")
	fun llmCellRecordsFileTierPromptVariant() {
		val params = llmCell().runParameters()

		// Issue #1587: the forked child resolves its declared model profile from the cell's own -D flags.
		val flags = llmCell().systemProperties(runId = "r", runsRoot = "out")
		val liveResolved =
			DispatcherModelProfiles.shipped
				.resolve(OllamaExecutorConfig.default().modelName, flags::get)
				.promptVariant.name
		assertThat(params.promptVariant).isEqualTo(liveResolved)
		assertThat(params.promptVariant).isNotEqualTo(RunParameters.DEFAULT_PROMPT_VARIANT)
	}

	@Test
	@DisplayName("an LLM cell that names a variant records that variant")
	fun llmCellRecordsItsExplicitPromptVariant() {
		val params = llmCell(promptVariant = PromptVariant.REVISED).runParameters()

		assertThat(params.promptVariant).isEqualTo("REVISED")
	}

	/**
	 * The slug is the resumption key, so two cells differing only in variant must not collide:
	 * a colliding id would make the driver skip the second arm as already-run, and the A/B
	 * comparison would silently be a comparison of one arm with itself.
	 */
	@Test
	@DisplayName("cells differing only in promptVariant get distinct slugs and run ids")
	fun promptVariantDiscriminatesTheSlug() {
		val baseline = llmCell(promptVariant = PromptVariant.BASELINE)
		val revised = llmCell(promptVariant = PromptVariant.REVISED)

		assertThat(baseline.slug).isNotEqualTo(revised.slug)
		assertThat(baseline.runId(1)).isNotEqualTo(revised.runId(1))
		assertThat(llmCell().slug).contains("pv-default")
		assertThat(revised.slug).contains("pv-REVISED")
	}

	/**
	 * `null` means "leave the run config's own resolution in place", so no `-D` may be emitted
	 * for it — emitting [PromptVariant.DEFAULT] explicitly would override a committed
	 * `dispatcher-defaults.properties` value the grid never asked to override. Mirrors the
	 * identical handling of `model`/`temperature`/`inferenceTimeoutSeconds`.
	 */
	@Test
	@DisplayName("promptVariant reaches the forked run as a -D only when the cell names one")
	fun promptVariantIsPassedAsASystemPropertyOnlyWhenSet() {
		val unset = llmCell().systemProperties(runId = "r", runsRoot = "/tmp")
		val set =
			llmCell(promptVariant = PromptVariant.REVISED)
				.systemProperties(runId = "r", runsRoot = "/tmp")

		assertThat(unset.containsKey(DispatcherRunConfig.PROP_PROMPT_VARIANT)).isEqualTo(false)
		assertThat(set[DispatcherRunConfig.PROP_PROMPT_VARIANT]).isEqualTo("REVISED")
	}

	/**
	 * The abort-snapshot path ([SweepCell.runParameters]) must agree with the live recording path
	 * ([ruleBasedRunParameters], what the DI-built recorder actually writes) for a rule-based cell
	 * with equivalent settings — see this class's KDoc for why disagreement here is a report bug,
	 * not just a cosmetic mismatch.
	 */
	@Test
	@DisplayName("SweepCell.runParameters() agrees with the live rule-based DI path for an equivalent cell")
	fun agreesWithLiveRuleBasedPath() {
		val cell = ruleBasedCell(inferenceTimeoutSeconds = 90L)

		val fromAbortPath = cell.runParameters()
		val fromLivePath =
			ruleBasedRunParameters(
				DispatcherRunConfig(
					tickPeriodMs = cell.tickPeriodMs,
					historyN = cell.historyN,
					maxActionsPerTick = checkNotNull(cell.maxActionsPerTick),
					inferenceTimeoutSeconds = 90L
				)
			)

		assertThat(fromAbortPath).isEqualTo(fromLivePath)
	}

	@Test
	@DisplayName("agreement holds for a default (null) inferenceTimeoutSeconds too")
	fun agreesWithLiveRuleBasedPathAtDefaultTimeout() {
		val cell = ruleBasedCell(inferenceTimeoutSeconds = null)

		val fromAbortPath = cell.runParameters()
		val fromLivePath =
			ruleBasedRunParameters(
				DispatcherRunConfig(
					tickPeriodMs = cell.tickPeriodMs,
					historyN = cell.historyN,
					maxActionsPerTick = checkNotNull(cell.maxActionsPerTick)
				)
			)

		assertThat(fromAbortPath).isEqualTo(fromLivePath)
	}

	/**
	 * The live rule-based recorder (`ruleBasedRunParameters`) ignores the model and temperature axes, so a
	 * cell that pins them must not split its aborted runs from its completed ones in the report grouping.
	 */
	@Test
	@DisplayName("a cell without a prompt records the live sentinels even when it pins model and temperature")
	fun promptlessCellsIgnorePinnedModelAndTemperature() {
		for (example in listOf(ExampleNames.SHUNTING_LOOP, ExampleNames.MULTI_TRAIN_LOOP)) {
			val pinned =
				ruleBasedCell().copy(example = example, model = "qwen2.5:7b-instruct", temperature = 0.7)

			assertThat(pinned.runParameters(), example).isEqualTo(ruleBasedCell().runParameters())
			assertThat(pinned.runParameters().model, example).isEqualTo("")
			assertThat(pinned.runParameters().temperature, example).isEqualTo(0.0)
		}
	}
}
