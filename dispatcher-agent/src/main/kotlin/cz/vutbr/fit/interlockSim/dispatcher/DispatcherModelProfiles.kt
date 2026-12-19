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

import cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.InputStream
import java.util.Properties

private val logger = KotlinLogging.logger {}

/**
 * The shipped model profiles (Issue #1587, SP11.1): one recorded profile per model, read from the committed
 * `dispatcher-model-profiles.properties` beside `dispatcher-defaults.properties`.
 *
 * Keys are `<profileId>.<key>`; `<profileId>.tag` names the model tag the profile is chosen by. Precedence of a
 * profile value: `-D` system property > profile > code. `dispatcher-defaults.properties` keeps the
 * default profile id (`defaultProfile`, Issue #1633), `tickPeriodMs`, `historyN` and the `watchdog*` keys; the
 * model-dependent keys moved here.
 *
 * Unlike `dispatcher-defaults.properties`, a broken profile file is not a WARN: a shipped profile that does not
 * load stops the LLM run (the rule-based arms never read it). It fails to load when a value is malformed, when it
 * names a tool mode this build does not have, when its lead time is not below the route TTL
 * ([ROUTE_TTL_SIM_SECONDS]), or when its `num_ctx` cannot hold the prompt budget of its surface plus its
 * `num_predict` (`PromptBudget.fits`, Issue #1637; checked again after the `-D` overrides). A `-D` override of the
 * lead time at or above the TTL gives one WARN instead.
 */
class DispatcherModelProfiles private constructor(
	/**
	 * The profiles by id, in the sorted order of their ids ([load] sorts the file's property names, whatever the
	 * file's own key order).
	 */
	val profiles: Map<String, DispatcherModelProfile>
) {
	/** The profile with [id], or `null`. */
	fun byId(id: String): DispatcherModelProfile? = profiles[id]

	/** The profile chosen by [tag] (`name` and `name:latest` are one tag), or `null`. */
	fun byTag(tag: String): DispatcherModelProfile? {
		val wanted = normalizeTag(tag)
		return profiles.values.firstOrNull { normalizeTag(it.tag) == wanted }
	}

	/**
	 * The default profile: the one the `defaultProfile` id of `dispatcher-defaults.properties` names (Issue #1633). Its
	 * tag is the model of a run with no `-D` model and no `-D` profile ([resolve]'s `defaultModel`); no model name is
	 * a code constant.
	 *
	 * @param fileProperties the committed-file lookup, defaulting to [DispatcherDefaultsResource.shipped]
	 * @throws IllegalStateException when the file names no default profile id, or one with no profile here
	 */
	fun defaultProfile(
		fileProperties: (String) -> String? = { key -> DispatcherDefaultsResource.shipped.lookup(key) }
	): DispatcherModelProfile {
		val id =
			checkNotNull(fileProperties(PROP_DEFAULT_PROFILE)?.takeIf { it.isNotBlank() }?.trim()) {
				"dispatcher-defaults.properties names no $PROP_DEFAULT_PROFILE (shipped profiles: ${profiles.keys})"
			}
		return checkNotNull(
			byId(id)
		) { "$PROP_DEFAULT_PROFILE=$id names no shipped model profile (shipped: ${profiles.keys})" }
	}

	/**
	 * The declared profile of an LLM run, resolved synchronously with no call to Ollama.
	 *
	 * The profile is the one `-Dinterlocksim.dispatcher.profile=<id>` names, else the one chosen by the model tag
	 * (the `-D` model, else [defaultModel], the tag of [defaultProfile]). With the profile flag,
	 * a `-D` model that differs from the profile's tag runs that tag on the named profile (`model` is then an
	 * override). Then each `-D` flag of a profile key overrides the profile's value and is listed in
	 * [DispatcherModelProfile.overrides]; a malformed `-D` value is a WARN and keeps the profile's value.
	 *
	 * @throws IllegalStateException when the tag has no shipped profile and no profile flag names one, or when the
	 *   profile flag names no shipped profile: the run does not start.
	 */
	fun resolve(
		defaultModel: String,
		properties: (String) -> String? = System::getProperty
	): DispatcherModelProfile {
		val flag = properties(PROP_PROFILE)?.takeIf { it.isNotBlank() }?.trim()
		val dModel = properties(DispatcherRunConfig.PROP_MODEL)?.takeIf { it.isNotBlank() }?.trim()
		val base =
			if (flag != null) {
				checkNotNull(byId(flag)) { "$PROP_PROFILE=$flag names no shipped model profile (shipped: ${profiles.keys})" }
			} else {
				val tag = dModel ?: defaultModel
				checkNotNull(byTag(tag)) {
					"The model tag '$tag' has no shipped model profile (shipped: ${profiles.keys}); name one with " +
						"-D$PROP_PROFILE=<id> to run it"
				}
			}
		val overrides = mutableListOf<String>()
		var profile = base
		if (flag != null && dModel != null && normalizeTag(dModel) != normalizeTag(base.tag)) {
			profile = profile.copy(tag = dModel, derivedTag = dModel)
			overrides += KEY_MODEL
		}
		profile = applyOverrides(profile, properties, overrides)
		profile = applyToolMode(profile, properties)
		// Issue #1637: a -D prompt variant can change the surface, and with it the budget.
		check(profile.promptBudgetFits) { profile.promptBudgetMisfit() }
		profile.warningLeadTimeSimSeconds?.let { lead ->
			if (KEY_WARNING_LEAD_TIME in overrides && lead >= ROUTE_TTL_SIM_SECONDS) {
				logger.warn {
					"$PROP_WARNING_LEAD_TIME=$lead is not below the route TTL of $ROUTE_TTL_SIM_SECONDS s; a warning that " +
						"early outlives the route it warns about"
				}
			}
		}
		return profile.copy(overrides = overrides.sorted())
	}

	companion object {
		/** Classpath resource name, resolved against this class's package like `dispatcher-defaults.properties`. */
		const val RESOURCE_NAME: String = "dispatcher-model-profiles.properties"

		/** Names the profile of the run when its model tag has none (or to run a tag on another profile). */
		const val PROP_PROFILE: String = "${DispatcherRunConfig.PREFIX}profile"

		/**
		 * The `-D` tool mode (Issue #1632): how a run selects the JSON-plan mode, applied after the prompt variant, so
		 * `-D...promptVariant=V2 -D...toolMode=JSON_PLAN` runs a V1 profile's model on it. A run axis since Issue #1631,
		 * not an override: it is not listed in [DispatcherModelProfile.overrides].
		 */
		const val PROP_TOOL_MODE: String = "${DispatcherRunConfig.PREFIX}toolMode"

		/**
		 * The key of `dispatcher-defaults.properties` that names the default profile id ([defaultProfile], Issue #1633).
		 * A key of its own, never [PROP_PROFILE]: the file only supplies the fallback tag, so the `-D` model and profile
		 * precedence of [resolve] is unchanged.
		 */
		const val PROP_DEFAULT_PROFILE: String = "${DispatcherRunConfig.PREFIX}defaultProfile"

		/** The `-D` override of the warning lead time of #1249. */
		const val PROP_WARNING_LEAD_TIME: String = "${DispatcherRunConfig.PREFIX}warningLeadTimeSimSeconds"

		/** The route TTL the warning lead time must stay below (R52 round 2 ruling of the traffic-simulation-expert). */
		const val ROUTE_TTL_SIM_SECONDS: Double = DefaultPathReservationService.DEFAULT_RESERVATION_TTL_SIM_SECONDS

		private const val KEY_MODEL = "model"
		private const val KEY_TAG = "tag"
		private const val KEY_DERIVED_TAG = "derivedTag"
		private const val KEY_EXPECTED_SHA = "expectedModelfileSha256"
		private const val KEY_EXPECTED_NUM_PREDICT = "expectedNumPredict"
		private const val KEY_THINK = "think"
		private const val KEY_NUM_CTX = "numCtx"
		private const val KEY_TEMPERATURE = "temperature"
		private const val KEY_TOOL_MODE = "toolMode"
		private const val KEY_PROMPT_VARIANT = "promptVariant"
		private const val KEY_INFERENCE_TIMEOUT = "inferenceTimeoutSeconds"
		private const val KEY_MAX_AGENT_ITERATIONS = "maxAgentIterations"
		private const val KEY_MAX_ACTIONS = "maxActionsPerTick"
		private const val KEY_BREAKER_THRESHOLD = "circuitBreakerFailureThreshold"
		private const val KEY_BREAKER_COOLDOWN = "circuitBreakerCooldownSeconds"
		private const val KEY_P95 = "expectedP95CycleLatencySeconds"
		private const val KEY_IDLE_BOUND = "idleBoundSimSeconds"
		private const val KEY_WARNING_LEAD_TIME = "warningLeadTimeSimSeconds"
		private const val KEY_MINIMUM_PACED_SPEED = "minimumPacedSpeed"
		private const val KEY_PROVISIONAL = "provisional"
		private const val KEY_TOKEN_FACTOR = "promptTokenFactor"
		private const val KEY_TOKEN_FACTOR_SOURCE = "promptTokenFactorSource"
		private const val KEY_TOKEN_FACTOR_PROVISIONAL = "promptTokenFactorProvisional"

		/** Every key a profile may carry. */
		val PROFILE_KEYS: Set<String> =
			setOf(
				KEY_TAG,
				KEY_DERIVED_TAG,
				KEY_EXPECTED_SHA,
				KEY_EXPECTED_NUM_PREDICT,
				KEY_THINK,
				KEY_NUM_CTX,
				KEY_TEMPERATURE,
				KEY_TOOL_MODE,
				KEY_PROMPT_VARIANT,
				KEY_INFERENCE_TIMEOUT,
				KEY_MAX_AGENT_ITERATIONS,
				KEY_MAX_ACTIONS,
				KEY_BREAKER_THRESHOLD,
				KEY_BREAKER_COOLDOWN,
				KEY_P95,
				KEY_IDLE_BOUND,
				KEY_WARNING_LEAD_TIME,
				KEY_MINIMUM_PACED_SPEED,
				KEY_PROVISIONAL,
				KEY_TOKEN_FACTOR,
				KEY_TOKEN_FACTOR_SOURCE,
				KEY_TOKEN_FACTOR_PROVISIONAL
			)

		/** The profile keys a `-D` flag (`interlocksim.dispatcher.<key>`) overrides. */
		val OVERRIDABLE_KEYS: List<String> =
			listOf(
				KEY_TEMPERATURE,
				KEY_PROMPT_VARIANT,
				KEY_INFERENCE_TIMEOUT,
				KEY_MAX_ACTIONS,
				KEY_BREAKER_THRESHOLD,
				KEY_BREAKER_COOLDOWN,
				KEY_IDLE_BOUND,
				KEY_WARNING_LEAD_TIME
			)

		/** The shipped profiles, loaded once; a shipped file that does not load throws on first use. */
		val shipped: DispatcherModelProfiles by lazy {
			load(
				checkNotNull(DispatcherModelProfiles::class.java.getResourceAsStream(RESOURCE_NAME)) {
					"Missing classpath resource '$RESOURCE_NAME'"
				}
			)
		}

		/** `name` and `name:latest` are one Ollama tag. */
		fun normalizeTag(tag: String): String = tag.trim().let { if (':' in it) it else "$it:latest" }

		/**
		 * Parses a profile file.
		 *
		 * @throws IllegalArgumentException when a profile does not load (see the class KDoc)
		 */
		fun load(stream: InputStream): DispatcherModelProfiles {
			val properties = Properties().apply { stream.use { load(it) } }
			val byId = linkedMapOf<String, MutableMap<String, String>>()
			for (name in properties.stringPropertyNames().sorted()) {
				val dot = name.indexOf('.')
				require(dot > 0) { "'$RESOURCE_NAME': key '$name' is not <profileId>.<key>" }
				val key = name.substring(dot + 1)
				require(key in PROFILE_KEYS) { "'$RESOURCE_NAME': unknown profile key '$name'" }
				byId.getOrPut(name.substring(0, dot)) { linkedMapOf() }[key] = properties.getProperty(name).trim()
			}
			val profiles = byId.mapValues { (id, values) -> profileOf(id, values) }
			val tags = profiles.values.groupBy { normalizeTag(it.tag) }.filterValues { it.size > 1 }
			require(tags.isEmpty()) { "'$RESOURCE_NAME': one tag has more than one profile: ${tags.keys}" }
			return DispatcherModelProfiles(profiles)
		}

		private fun profileOf(
			id: String,
			values: Map<String, String>
		): DispatcherModelProfile {
			/**
			 * The value of [key], `null` when the profile declares none. A present empty value is malformed, the same
			 * malformed tier a garbage value is (fix round 2, Copilot thread E1, #1587): the loader used to filter it
			 * away silently, so `<profileId>.temperature=` fell back to the code tier without saying so.
			 */
			fun raw(key: String): String? {
				val value = values[key] ?: return null
				require(value.isNotBlank()) { "Profile '$id': $key is empty" }
				return value
			}

			fun <T> parsed(
				key: String,
				parse: (String) -> T?
			): T? = raw(key)?.let { requireNotNull(parse(it)) { "Profile '$id': malformed $key='$it'" } }
			val tag = requireNotNull(raw(KEY_TAG)) { "Profile '$id' has no $KEY_TAG" }
			val toolMode =
				parsed(KEY_TOOL_MODE, ::toolModeOf)
					?: ToolMode.INLINED_TOOL_CALLS
			val lead = parsed(KEY_WARNING_LEAD_TIME, String::toDoubleOrNull)
			require(lead == null || lead < ROUTE_TTL_SIM_SECONDS) {
				"Profile '$id': the warning lead time $lead s is not below the route TTL of $ROUTE_TTL_SIM_SECONDS s"
			}
			val profile =
				DispatcherModelProfile(
					id = id,
					tag = tag,
					derivedTag = raw(KEY_DERIVED_TAG) ?: tag,
					expectedModelfileSha256 = raw(KEY_EXPECTED_SHA),
					expectedNumPredict = parsed(KEY_EXPECTED_NUM_PREDICT, String::toIntOrNull),
					think = parsed(KEY_THINK, String::toBooleanStrictOrNull),
					numCtx = parsed(KEY_NUM_CTX, String::toLongOrNull) ?: DEFAULT_NUM_CTX,
					temperature = parsed(KEY_TEMPERATURE, String::toFloatOrNull) ?: DEFAULT_TEMPERATURE,
					toolMode = toolMode,
					promptVariant = parsed(KEY_PROMPT_VARIANT, PromptVariant::parse) ?: DispatcherRunConfig.DEFAULT_PROMPT_VARIANT,
					inferenceTimeoutSeconds =
						parsed(KEY_INFERENCE_TIMEOUT, String::toLongOrNull) ?: DispatcherRunConfig.DEFAULT_INFERENCE_TIMEOUT_SECONDS,
					maxAgentIterations = parsed(KEY_MAX_AGENT_ITERATIONS, String::toIntOrNull) ?: DEFAULT_MAX_AGENT_ITERATIONS,
					maxActionsPerTick =
						parsed(
							KEY_MAX_ACTIONS,
							String::toIntOrNull
						) ?: DispatcherRunConfig.DEFAULT_MAX_ACTIONS_PER_TICK,
					circuitBreakerFailureThreshold =
						parsed(KEY_BREAKER_THRESHOLD, String::toIntOrNull)
							?: DispatcherRunConfig.DEFAULT_CIRCUIT_BREAKER_FAILURE_THRESHOLD,
					circuitBreakerCooldownSeconds =
						parsed(KEY_BREAKER_COOLDOWN, String::toDoubleOrNull)
							?: DispatcherRunConfig.DEFAULT_CIRCUIT_BREAKER_COOLDOWN_SECONDS,
					expectedP95CycleLatencySeconds = parsed(KEY_P95, String::toDoubleOrNull),
					idleBoundSimSeconds =
						parsed(KEY_IDLE_BOUND, String::toDoubleOrNull) ?: DispatcherRunConfig.DEFAULT_IDLE_BOUND_SIM_SECONDS,
					warningLeadTimeSimSeconds = lead,
					minimumPacedSpeed =
						parsed(KEY_MINIMUM_PACED_SPEED, String::toDoubleOrNull)
							?: DispatcherModelProfile.DEFAULT_MINIMUM_PACED_SPEED,
					provisional = parsed(KEY_PROVISIONAL, String::toBooleanStrictOrNull) ?: false,
					promptTokenFactor =
						parsed(KEY_TOKEN_FACTOR, String::toDoubleOrNull) ?: DispatcherModelProfile.DEFAULT_PROMPT_TOKEN_FACTOR,
					promptTokenFactorSource =
						raw(KEY_TOKEN_FACTOR_SOURCE) ?: DispatcherModelProfile.DEFAULT_PROMPT_TOKEN_FACTOR_SOURCE,
					promptTokenFactorProvisional = parsed(KEY_TOKEN_FACTOR_PROVISIONAL, String::toBooleanStrictOrNull) ?: true
				)
			require(profile.promptBudgetFits) { profile.promptBudgetMisfit() }
			return profile
		}

		/**
		 * Applies the `-D` flag of each [OVERRIDABLE_KEYS] key that parses, recording its key in [overrides] only when
		 * the value differs from the profile's own.
		 */
		private fun applyOverrides(
			profile: DispatcherModelProfile,
			properties: (String) -> String?,
			overrides: MutableList<String>
		): DispatcherModelProfile {
			var result = profile
			for (key in OVERRIDABLE_KEYS) {
				val property = "${DispatcherRunConfig.PREFIX}$key"
				val raw = properties(property)?.takeIf { it.isNotBlank() }?.trim() ?: continue
				val next =
					try {
						overridden(result, key, raw)
					} catch (e: IllegalArgumentException) {
						// It parsed, but the profile's own checks refuse it (kotlin-tech-lead Phase 4 F5).
						logger.warn {
							"Ignoring out of range $property='$raw': ${e.message}; keeping profile '${profile.id}' value"
						}
						continue
					}
				if (next == null) {
					logger.warn { "Ignoring unparseable $property='$raw'; keeping profile '${profile.id}' value" }
				} else {
					// TSE ruling F3: a value equal to the profile's own is no override (profileMatch stays true).
					if (next != result) overrides += key
					result = next
				}
			}
			return result
		}

		/**
		 * Applies the `-D` tool mode ([PROP_TOOL_MODE]) as a run axis (Issue #1631 item 5, ruling of #1636 fork 2): after
		 * the `-D` prompt variant (JSON_PLAN needs the V2 surface the variant flag may select, Issue #1632), and not
		 * listed in [DispatcherModelProfile.overrides], so a run of a profile in another tool mode keeps `profileMatch`;
		 * the run JSON records the mode as `modelProfile.toolMode`. An unknown mode, or one the profile's checks refuse
		 * (JSON_PLAN on a V1 variant), is a WARN and keeps the profile's mode.
		 */
		private fun applyToolMode(
			profile: DispatcherModelProfile,
			properties: (String) -> String?
		): DispatcherModelProfile {
			val raw = properties(PROP_TOOL_MODE)?.takeIf { it.isNotBlank() }?.trim() ?: return profile
			val mode = toolModeOf(raw)
			if (mode == null) {
				logger.warn { "Ignoring unparseable $PROP_TOOL_MODE='$raw'; keeping profile '${profile.id}' value" }
				return profile
			}
			return try {
				profile.copy(toolMode = mode)
			} catch (e: IllegalArgumentException) {
				logger.warn { "Ignoring $PROP_TOOL_MODE='$raw': ${e.message}; keeping profile '${profile.id}' value" }
				profile
			}
		}

		/** [profile] with [key] set to [raw], or `null` when [raw] does not parse; the profile's checks apply. */
		private fun overridden(
			profile: DispatcherModelProfile,
			key: String,
			raw: String
		): DispatcherModelProfile? =
			when (key) {
				KEY_TEMPERATURE -> raw.toFloatOrNull()?.let { profile.copy(temperature = it) }
				KEY_PROMPT_VARIANT -> PromptVariant.parse(raw)?.let { profile.copy(promptVariant = it) }
				KEY_INFERENCE_TIMEOUT -> raw.toLongOrNull()?.let { profile.copy(inferenceTimeoutSeconds = it) }
				KEY_MAX_ACTIONS -> raw.toIntOrNull()?.let { profile.copy(maxActionsPerTick = it) }
				KEY_BREAKER_THRESHOLD -> raw.toIntOrNull()?.let { profile.copy(circuitBreakerFailureThreshold = it) }
				KEY_BREAKER_COOLDOWN -> raw.toDoubleOrNull()?.let { profile.copy(circuitBreakerCooldownSeconds = it) }
				KEY_IDLE_BOUND -> raw.toDoubleOrNull()?.let { profile.copy(idleBoundSimSeconds = it) }
				KEY_WARNING_LEAD_TIME -> raw.toDoubleOrNull()?.let { profile.copy(warningLeadTimeSimSeconds = it) }
				else -> null
			}

		/** The [ToolMode] named [name], or `null`. */
		private fun toolModeOf(name: String): ToolMode? = ToolMode.entries.firstOrNull { it.name == name }

		/** Code tier of `numCtx` for a profile that leaves it out (see `OllamaExecutorConfig.contextWindowTokens`). */
		private const val DEFAULT_NUM_CTX: Long = 16_384L

		/** Code tier of `temperature` for a profile that leaves it out. */
		private const val DEFAULT_TEMPERATURE: Float = 0.28f

		/** Code tier of `maxAgentIterations` for a profile that leaves it out. */
		private const val DEFAULT_MAX_AGENT_ITERATIONS: Int = 20
	}
}
