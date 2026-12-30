/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptBudget
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How the dispatcher talks to the model (Issue #1587). Each mode comes with the leaf that builds it, and a profile that
 * names a mode this build does not have fails to load. The two tool-call modes send the same text for a tool result
 * (the tool's name, whether it failed, the output); they differ in the message that carries it (Issue #1638).
 */
enum class ToolMode {
	/**
	 * Today's transport: Koog's native tool calls, with each tool result folded into the text of a `role=user` message
	 * (`ToolResultInliningPromptExecutor`).
	 */
	INLINED_TOOL_CALLS,

	/**
	 * Koog's native tool calls, with each tool result sent as an Ollama `role=tool` message whose content names the
	 * tool and its outcome (`NativeToolResultPromptExecutor`, Issue #1638).
	 */
	NATIVE_TOOL_RESULTS,

	/**
	 * The JSON-plan mode (Issue #1632): one `/api/chat` call per cycle with Ollama's `format` (a JSON schema of the
	 * V2 commands) and a sampling `seed`, never with `tools`; the model thinks once and answers one action list
	 * (`JsonPlanDispatchAgent`). V2 only: a profile with this mode and a V1 prompt variant does not load.
	 */
	JSON_PLAN
}

/**
 * The declared model profile of an LLM run (Issue #1587, SP11.1): how the dispatcher runs on one model.
 *
 * Resolved synchronously from the model tag while the run is wired ([DispatcherModelProfiles.resolve]), with no call
 * to Ollama, from the committed `dispatcher-model-profiles.properties`. The wiring-time consumers read it: the
 * `OllamaExecutorConfig` single (tag, temperature, `num_ctx`, `think`, iterations, timeout), the
 * `KoogAgentPlanAdapter` timeout and breaker, the `SinkHolder` action cap, the prompt variant of `KoogAgentFactory`
 * and the idle-work bound of the run watchdog. The measured part (the Modelfile hash and `num_predict` that
 * `/api/show` reports) stays in `ModelProfileHolder`; [recordOf] joins the two for the run JSON.
 *
 * A rule-based arm has no model and never reads a profile (ruling R8 of #1485).
 *
 * @property id The profile id, the `<profileId>` of the properties keys.
 * @property tag The model tag the profile is chosen by (`name` and `name:latest` are one tag).
 * @property derivedTag The tag the requests name as `model`: the derived local tag whose Modelfile carries the cap.
 * @property expectedModelfileSha256 The SHA-256 the derived tag's Modelfile should have, taken as
 *   [ModelProfileRecord.modelfileSha256] takes it; `null` when not pinned.
 * @property expectedNumPredict The `num_predict` the derived tag's Modelfile should set; `null` for no cap.
 * @property think The `think` flag sent to Ollama; `null` sends no `think` key at all.
 * @property numCtx The fixed context window (`num_ctx`) of every request.
 * @property temperature The sampling temperature.
 * @property toolMode How the dispatcher talks to the model.
 * @property promptVariant The DISPATCHER prompt revision; the tool surface follows from it (ADR part 2 §2.3).
 * @property inferenceTimeoutSeconds The wall-clock deadline of one LLM cycle.
 * @property maxAgentIterations Koog's node-iteration cap of one cycle.
 * @property maxActionsPerTick The cap on actuator emissions accepted per cycle.
 * @property circuitBreakerFailureThreshold Consecutive failed cycles before the breaker opens.
 * @property circuitBreakerCooldownSeconds Simulated seconds the open breaker waits before it probes.
 * @property expectedP95CycleLatencySeconds The p95 wall-clock cycle latency the profile expects; `null` = not measured.
 * @property idleBoundSimSeconds The idle bound of the run watchdog's idle-work trigger (#1485), simulated seconds.
 * @property warningLeadTimeSimSeconds The warning lead time of #1249 in simulated seconds, below the route TTL;
 *   `null` = not set for this model yet.
 * @property minimumPacedSpeed The lowest rate the R10 pacing controller paces an LLM run at (Issue #1618), simulated
 *   seconds per wall second; provisional 0.1x ([DEFAULT_MINIMUM_PACED_SPEED]).
 * @property provisional `true` marks a profile as not accepted yet. `false` does not say that the profile passed an
 *   acceptance test: `qwen25-7b-instruct` is `false` and runs on the V1 tools, which the acceptance harness refuses.
 * @property promptTokenFactor The calibration factor of the prompt budget (Issue #1637): measured
 *   `prompt_eval_count` per `PromptTokenEstimate` token, one per profile, measured once.
 * @property promptTokenFactorSource Where [promptTokenFactor] comes from (the measurement, or the tokenizer family
 *   it is taken from).
 * @property promptTokenFactorProvisional `true` while [promptTokenFactor] is not measured on this profile's model.
 * @property overrides The keys a `-D` flag changed for this run, sorted; empty for the shipped values.
 */
data class DispatcherModelProfile(
	val id: String,
	val tag: String,
	val derivedTag: String,
	val expectedModelfileSha256: String?,
	val expectedNumPredict: Int?,
	val think: Boolean?,
	val numCtx: Long,
	val temperature: Float,
	val toolMode: ToolMode,
	val promptVariant: PromptVariant,
	val inferenceTimeoutSeconds: Long,
	val maxAgentIterations: Int,
	val maxActionsPerTick: Int,
	val circuitBreakerFailureThreshold: Int,
	val circuitBreakerCooldownSeconds: Double,
	val expectedP95CycleLatencySeconds: Double?,
	val idleBoundSimSeconds: Double,
	val warningLeadTimeSimSeconds: Double?,
	val minimumPacedSpeed: Double = DEFAULT_MINIMUM_PACED_SPEED,
	val provisional: Boolean = false,
	val overrides: List<String> = emptyList(),
	val promptTokenFactor: Double = DEFAULT_PROMPT_TOKEN_FACTOR,
	val promptTokenFactorSource: String = DEFAULT_PROMPT_TOKEN_FACTOR_SOURCE,
	val promptTokenFactorProvisional: Boolean = true
) {
	init {
		require(id.isNotBlank() && '.' !in id) { "A profile id is a non-blank name without a dot, was '$id'" }
		require(tag.isNotBlank()) { "Profile '$id': the tag is blank" }
		require(derivedTag.isNotBlank()) { "Profile '$id': the derived tag is blank" }
		require(numCtx > 0) { "Profile '$id': numCtx must be > 0, was $numCtx" }
		// [0, 1], not Ollama's [0, 2]: the range OllamaExecutorConfig itself enforces, so a profile never declares a
		// temperature the executor would refuse at wiring; above 1 a dispatcher samples tool calls too freely.
		require(toolMode != ToolMode.JSON_PLAN || promptVariant.toolSurface == ToolSurface.V2) {
			"Profile '$id': tool mode ${ToolMode.JSON_PLAN} exists on the V2 surface only, the prompt variant " +
				"$promptVariant is ${promptVariant.toolSurface}"
		}
		require(toolMode != ToolMode.JSON_PLAN || !promptVariant.asksForRealToolCalls) {
			"Profile '$id': the prompt variant $promptVariant asks for real tool calls, but tool mode " +
				"${ToolMode.JSON_PLAN} has no real tool calls"
		}
		require(temperature in 0f..1f) { "Profile '$id': temperature must be in [0, 1], was $temperature" }
		require(inferenceTimeoutSeconds >= 1) { "Profile '$id': inferenceTimeoutSeconds must be >= 1" }
		require(maxAgentIterations >= 1) { "Profile '$id': maxAgentIterations must be >= 1" }
		require(maxActionsPerTick >= 1) { "Profile '$id': maxActionsPerTick must be >= 1" }
		require(circuitBreakerFailureThreshold >= 1) { "Profile '$id': circuitBreakerFailureThreshold must be >= 1" }
		require(circuitBreakerCooldownSeconds > 0 && circuitBreakerCooldownSeconds.isFinite()) {
			"Profile '$id': circuitBreakerCooldownSeconds must be > 0 and finite"
		}
		require(
			expectedP95CycleLatencySeconds == null ||
				(expectedP95CycleLatencySeconds > 0 && expectedP95CycleLatencySeconds.isFinite())
		) {
			"Profile '$id': expectedP95CycleLatencySeconds must be > 0 and finite"
		}
		// A non-positive one is Ollama's own "no cap" (`ModelfileHashSource.numPredictOf` reports none for it), so a
		// declared cap of 0 or -1 could never match what Ollama reports: the omission is the one no-cap form.
		require(expectedNumPredict == null || expectedNumPredict > 0) {
			"Profile '$id': expectedNumPredict must be > 0 or omitted; 'no cap' is an omitted key"
		}
		require(idleBoundSimSeconds > 0 && idleBoundSimSeconds.isFinite()) {
			"Profile '$id': idleBoundSimSeconds must be > 0 and finite"
		}
		require(
			warningLeadTimeSimSeconds == null || (warningLeadTimeSimSeconds > 0 && warningLeadTimeSimSeconds.isFinite())
		) {
			"Profile '$id': warningLeadTimeSimSeconds must be > 0 and finite"
		}
		require(promptTokenFactor > 0 && promptTokenFactor.isFinite()) {
			"Profile '$id': promptTokenFactor must be > 0 and finite"
		}
		require(minimumPacedSpeed in SimulationPacing.MIN_SPEED..SimulationPacing.MAX_SPEED) {
			"Profile '$id': minimumPacedSpeed must be in [${SimulationPacing.MIN_SPEED}..${SimulationPacing.MAX_SPEED}], " +
				"was $minimumPacedSpeed"
		}
	}

	/** The prompt budget of this profile's surface with its calibration factor (Issue #1637). */
	val promptBudget: PromptBudget
		get() = PromptBudget(promptVariant.toolSurface, promptTokenFactor)

	/**
	 * Whether the prompt budget of this profile's surface plus its `num_predict` stays below its `num_ctx`
	 * ([PromptBudget.fits], Issue #1637).
	 */
	val promptBudgetFits: Boolean
		get() = PromptBudget.fits(promptVariant.toolSurface, numCtx, expectedNumPredict)

	/** Why this profile's `num_ctx` cannot hold its prompt budget and its output, for a load failure. */
	internal fun promptBudgetMisfit(): String =
		"Profile '$id': num_ctx $numCtx cannot hold the ${promptVariant.toolSurface} prompt budget of " +
			"${PromptBudget.totalOf(promptVariant.toolSurface)} tokens plus num_predict ${expectedNumPredict ?: 0} " +
			"(Issue #1637)"

	companion object {
		/**
		 * The calibration factor of a profile that sets none: 1.0, from the offline calibration of
		 * `PromptTokenEstimate` against the Qwen2.5 `tokenizer.json` (within 3 %), not from a measured
		 * `prompt_eval_count`.
		 */
		const val DEFAULT_PROMPT_TOKEN_FACTOR: Double = 1.0

		/** The source of [DEFAULT_PROMPT_TOKEN_FACTOR]. */
		const val DEFAULT_PROMPT_TOKEN_FACTOR_SOURCE: String =
			"PromptTokenEstimate offline calibration on the Qwen2.5 tokenizer, 2026-10-31; not measured on prompt_eval_count"

		/** The code tier of [minimumPacedSpeed]: 0.1x, provisional (Issue #1618; the PR may tune it). */
		const val DEFAULT_MINIMUM_PACED_SPEED: Double = SimulationPacing.MIN_SPEED
	}

	/**
	 * Whether the measured part [measured] equals this declared profile: the Modelfile hash (when this profile pins
	 * one) and `num_predict`. `null` when the read did not measure (the Modelfile hash is absent).
	 */
	fun matches(measured: ModelProfileRecord): Boolean? {
		val hash = measured.modelfileSha256 ?: return null
		val hashMatches = expectedModelfileSha256 == null || expectedModelfileSha256 == hash
		return hashMatches && expectedNumPredict == measured.numPredict
	}

	/**
	 * The run JSON's model profile: the measured part [measured] with this declared profile's values that
	 * `RunParameters` does not already hold, so every value is recorded exactly once.
	 *
	 * `profileMatch` is `false` whenever a `-D` flag overrode a profile value ([overrides] not empty; Issue #1636):
	 * such a run did not run the profile as declared, whatever Ollama reports. Otherwise it is [matches].
	 */
	fun recordOf(measured: ModelProfileRecord): ModelProfileRecord =
		measured.copy(
			profileId = id,
			think = think,
			numCtx = numCtx,
			toolMode = toolMode.name,
			maxAgentIterations = maxAgentIterations,
			expectedP95CycleLatencySeconds = expectedP95CycleLatencySeconds,
			idleBoundSimSeconds = idleBoundSimSeconds,
			warningLeadTimeSimSeconds = warningLeadTimeSimSeconds,
			profileMatch =
				when {
					overrides.isNotEmpty() -> false
					else -> matches(measured)
				},
			profileOverrides = overrides,
			minimumPacedSpeed = minimumPacedSpeed
		)
}

/**
 * The run recorder's model-profile provider of an LLM run declared with this profile (Issue #1587): the measured read
 * of [measured] (`ModelProfileHolder::awaitBlocking`) joined with this profile by [DispatcherModelProfile.recordOf].
 * A measured part that does not match the declared one gives one WARN per run, however many snapshots are built.
 */
fun DispatcherModelProfile.runRecordProvider(measured: () -> ModelProfileRecord?): () -> ModelProfileRecord? {
	val warned = AtomicBoolean(false)
	return {
		measured()?.let(::recordOf)?.also { record ->
			// The WARN is about the measured part only; an override is already listed in profileOverrides.
			if (matches(record) == false && warned.compareAndSet(false, true)) {
				profileLogger.warn {
					"The model profile '$id' does not match what Ollama reports for '${record.tag}': expected Modelfile " +
						"${expectedModelfileSha256 ?: "(not pinned)"} and num_predict ${expectedNumPredict ?: "(none)"}, " +
						"measured ${record.modelfileSha256} and ${record.numPredict ?: "(none)"}"
				}
			}
		}
	}
}

private val profileLogger = KotlinLogging.logger {}
