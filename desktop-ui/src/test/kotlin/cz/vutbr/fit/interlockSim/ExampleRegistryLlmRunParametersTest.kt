/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepCell
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Unit tests for [ExampleRegistry.llmRunParameters] (Issue #834, SP2c.11), the LLM arm's real
 * `RunParameters`-recording site (`createShuntingLoopAIExample`/`createShuntingLoopAIGuiExample`).
 *
 * Since Issue #1587 the model-dependent values come from the run's declared [DispatcherModelProfile];
 * `tickPeriodMs` and `historyN` stay values of [DispatcherRunConfig]. Both are plain data classes, so
 * the exact mapping the LLM examples wire can be exercised without a live simulation context or Ollama.
 *
 * @since Issue #834 (SP2c.11 — inferenceTimeoutSeconds/promptVariant threading)
 */
@DisplayName("ExampleRegistry.llmRunParameters records the declared model profile (#834, #1587)")
class ExampleRegistryLlmRunParametersTest {
	private val registry = ExampleRegistry()
	private val defaultProfile = checkNotNull(DispatcherModelProfiles.shipped.byTag(DEFAULT_TAG))

	@Test
	@DisplayName("inferenceTimeoutSeconds is carried through from the profile")
	fun carriesInferenceTimeoutFromProfile() {
		val params = registry.llmRunParameters(defaultProfile.copy(inferenceTimeoutSeconds = 90L), DispatcherRunConfig())

		assertThat(params.inferenceTimeoutSeconds).isEqualTo(90L)
	}

	/**
	 * Issue #1058: the breaker knobs are part of the run's identity — a run whose breaker opened
	 * after 2 failures is a different experiment from one that opened after 8.
	 */
	@Test
	@DisplayName("circuit-breaker knobs are carried through from the profile (#1058)")
	fun carriesCircuitBreakerKnobsFromProfile() {
		val params =
			registry.llmRunParameters(
				defaultProfile.copy(circuitBreakerFailureThreshold = 5, circuitBreakerCooldownSeconds = 120.0),
				DispatcherRunConfig()
			)

		assertThat(params.circuitBreakerFailureThreshold).isEqualTo(5)
		assertThat(params.circuitBreakerCooldownSeconds).isEqualTo(120.0)
	}

	@Test
	@DisplayName("a JSON-plan run records its sampling seed; a tool-calling run records none (#1632)")
	fun jsonPlanRunRecordsItsSamplingSeed() {
		val jsonPlan = defaultProfile.copy(promptVariant = PromptVariant.V2, toolMode = ToolMode.JSON_PLAN)
		val config = DispatcherRunConfig(samplingSeed = 7L)

		assertThat(registry.llmRunParameters(jsonPlan, config).seed).isEqualTo(7L)
		assertThat(registry.llmRunParameters(defaultProfile, config).seed).isEqualTo(null)
	}

	@Test
	@DisplayName("the default profile records its REVISED prompt, not the untracked-variant sentinel")
	fun promptVariantRecordsTheProfileVariant() {
		val params = registry.llmRunParameters(defaultProfile, DispatcherRunConfig())

		assertThat(params.promptVariant).isEqualTo(PromptVariant.REVISED.name)
		assertThat(params.promptVariant).isNotEqualTo(RunParameters.DEFAULT_PROMPT_VARIANT)
	}

	@Test
	@DisplayName("a profile whose every value differs is seen in the recorded parameters")
	fun everyProfileValueReachesTheRunParameters() {
		val profile =
			DispatcherModelProfile(
				id = "other",
				tag = "other:1",
				derivedTag = "other-capped:1",
				expectedModelfileSha256 = "abc",
				expectedNumPredict = 1000,
				think = false,
				numCtx = 8192L,
				temperature = 0.6f,
				toolMode = ToolMode.INLINED_TOOL_CALLS,
				promptVariant = PromptVariant.REVISED_STRUCTURAL,
				inferenceTimeoutSeconds = 45L,
				maxAgentIterations = 9,
				maxActionsPerTick = 2,
				circuitBreakerFailureThreshold = 5,
				circuitBreakerCooldownSeconds = 90.0,
				expectedP95CycleLatencySeconds = 12.0,
				idleBoundSimSeconds = 222.0,
				warningLeadTimeSimSeconds = 33.0
			)

		val params = registry.llmRunParameters(profile, DispatcherRunConfig(tickPeriodMs = 250L, historyN = 5))

		assertThat(params)
			.isEqualTo(
				RunParameters(
					tickPeriodMs = 250L,
					historyN = 5,
					temperature = 0.6f.toDouble(),
					maxActionsPerTick = 2,
					model = "other-capped:1",
					seed = null,
					inferenceTimeoutSeconds = 45L,
					promptVariant = "REVISED_STRUCTURAL",
					circuitBreakerFailureThreshold = 5,
					circuitBreakerCooldownSeconds = 90.0
				)
			)
	}

	/**
	 * Agreement with [SweepCell.runParameters]: an LLM cell's abort snapshot must match what the
	 * live LLM example would record for the equivalent settings, or an aborted sweep run groups
	 * into a different report cell than its completed siblings. The live path is the forked child's
	 * own resolution: the shipped profiles under exactly the cell's `-D` flags.
	 */
	@Test
	@DisplayName("SweepCell.runParameters() agrees with the live LLM path for an equivalent cell")
	fun agreesWithLiveLlmPath() {
		val cell =
			SweepCell(
				example = ExampleNames.SHUNTING_LOOP_AI,
				model = DEFAULT_TAG,
				temperature = 0.5,
				tickPeriodMs = 250L,
				historyN = 5,
				maxActionsPerTick = 2,
				inferenceTimeoutSeconds = 90L
			)

		assertThat(cell.runParameters()).isEqualTo(livePathOf(cell))
		assertThat(cell.runParameters().inferenceTimeoutSeconds).isEqualTo(90L)
		assertThat(cell.runParameters().temperature).isEqualTo(0.5f.toDouble())
	}

	/**
	 * The omitted-axis case (review finding #7, Issue #834): an LLM cell that pins *none* of
	 * model/temperature/inferenceTimeoutSeconds/promptVariant must still agree with the live path,
	 * because both resolve every omitted axis through the same profile.
	 */
	@Test
	@DisplayName("agreement holds for an LLM cell that omits model, temperature, timeout and promptVariant")
	fun agreesWithLiveLlmPathForAllAxesOmitted() {
		val cell =
			SweepCell(
				example = ExampleNames.SHUNTING_LOOP_AI,
				model = null,
				temperature = null,
				tickPeriodMs = 250L,
				historyN = 5,
				maxActionsPerTick = 2,
				inferenceTimeoutSeconds = null,
				promptVariant = null
			)

		assertThat(cell.runParameters()).isEqualTo(livePathOf(cell))
		assertThat(cell.runParameters().promptVariant).isEqualTo(PromptVariant.REVISED.name)
	}

	@Test
	@DisplayName("the default profile records KoogAgentPlanAdapter's own default inference timeout")
	fun defaultInferenceTimeoutMatchesAdapterDefault() {
		val params = registry.llmRunParameters(defaultProfile, DispatcherRunConfig())

		assertThat(params.inferenceTimeoutSeconds).isEqualTo(KoogAgentPlanAdapter.DEFAULT_TIMEOUT_SECONDS)
	}

	/** What the forked child of [cell] records: its profile from the cell's `-D` flags, its run config's ticks. */
	private fun livePathOf(cell: SweepCell): RunParameters {
		val flags = cell.systemProperties(runId = "r", runsRoot = "out")
		val profile = DispatcherModelProfiles.shipped.resolve(OllamaExecutorConfig.default().modelName, flags::get)
		return registry.llmRunParameters(profile, DispatcherRunConfig.fromProperties(properties = flags::get))
	}

	private companion object {
		const val DEFAULT_TAG = "qwen2.5:7b-instruct"
	}
}
