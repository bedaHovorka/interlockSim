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

import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Per-run dispatcher settings supplied from outside the JVM (SP2c.24, Issue #847).
 *
 * ## Why this exists
 *
 * #847's parameter grid needs to vary the dispatcher's behaviour between runs. Before this class
 * there was no way to do that at all: `model` and `temperature` were compile-time defaults on
 * [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig], and `tickPeriodMs`,
 * `historyN` and `maxActionsPerTick` were recorded into every run JSON as the `-1`
 * "not applicable" sentinel because their only consumers
 * (`DispatchTickLoop`, removed by Issue #1620, and [ActionValidator]) were never
 * constructed in production — the live path is [AgentLoopDriver].
 *
 * ## Why system properties rather than environment variables
 *
 * The sweep driver forks one JVM per run so it can impose a real wall-clock timeout and keep runs
 * isolated. `-D` flags are the natural per-process channel there, they need no shell, and they are
 * trivially settable from a test. `OLLAMA_BASE_URL` stays an environment variable — it is machine
 * configuration, not a grid axis.
 *
 * Every property is optional; an absent or unparseable value falls back to the corresponding
 * default, which reproduces the behaviour that existed before this class. An unparseable value is
 * logged at WARN rather than failing the run: a malformed `-D` must not silently become a
 * *different* measurement, but it must also not lose an hour of unattended sweep.
 *
 * ## Configuration precedence (Issue #834, SP2c.11)
 *
 * Since Issue #1587 an LLM run takes its model-dependent values ([temperature], [maxActionsPerTick],
 * [inferenceTimeoutSeconds], [promptVariant], the breaker knobs and [idleBoundSimSeconds]) from its declared
 * [DispatcherModelProfile] (`-D` > profile > code); the fields stay here for the rule-based arms' run record, whose
 * committed-file tier no longer carries them, so they resolve `-D` > code. [model] keeps its committed key
 * ([DispatcherDefaultsResource]): `-D` picks a model over the committed one, and whichever tag results names the
 * profile the run resolves ([DispatcherModelProfiles.resolve]).
 *
 * [tickPeriodMs], [historyN], [maxActionsPerTick], [inferenceTimeoutSeconds] and [promptVariant]
 * each resolve in this order:
 *
 * ```
 * JVM system property (-Dinterlocksim.dispatcher.*)  >  committed properties resource  >  code
 * fallback constant (DEFAULT_*)
 * ```
 *
 * The committed resource is [DispatcherDefaultsResource.shipped]
 * (`dispatcher-defaults.properties`, same key names as the `-D` properties). This is the layer
 * #834 adds: a chosen default can now be *committed* — edited in that file, reviewed in a diff,
 * cited in a commit body — without touching Kotlin source. The system property still wins, so the
 * sweep driver's forked-JVM `-D` mechanism is unaffected by this file's existence. A missing or
 * malformed resource behaves exactly like an absent/malformed `-D` value: WARN and fall back to
 * the code constant, never an exception (see [DispatcherDefaultsResource]'s KDoc for the file-level
 * failure handling, and [parseOrDefault] for the shared value-level handling).
 *
 * [model] and [temperature] deliberately do **not** gain this file tier here: they are `null`
 * unless a `-D` flag names them. A `-D` [model] names the tag whose profile resolves
 * ([DispatcherModelProfiles.resolve]; the file-tier fallback tag is the `model` that
 * [cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig.default] reads, one source per
 * key), and the [temperature] is not live anywhere — an LLM run's is its profile's, and reaching it
 * through this value would be a second, competing source of the profile's.
 *
 * @property model Ollama model tag; `null` keeps [executor.OllamaExecutorConfig]'s default.
 * @property temperature Sampling temperature; `null` keeps the executor default.
 * @property tickPeriodMs Minimum wall-clock spacing between driver cycles, enforced by
 *   [AgentLoopDriver]. `0` (the default) means "as fast as the snapshot signal allows", which is
 *   the pre-#847 behaviour. See [AgentLoopDriver] for why this is a wall-clock and not a
 *   simulated-time period on the async path.
 * @property historyN Capacity of the per-cycle history block rendered into the LLM prompt.
 *   `0` disables the block entirely, which is what makes it usable as an A/B axis.
 * @property maxActionsPerTick Cap on non-NoOp actuator emissions accepted per agent cycle,
 *   enforced by [cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder].
 * @property runId Run identifier the recorder must use instead of a fresh UUID. The sweep driver
 *   assigns a deterministic id per grid cell so an interrupted sweep can tell which cells already
 *   have a result file.
 * @property runsRoot Directory the per-run JSON is written under; `null` keeps
 *   [cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore.DEFAULT_ROOT].
 * @property inferenceTimeoutSeconds Maximum wall-clock time a single LLM cycle may take before
 *   [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] gives up and falls back
 *   to the rule-based dispatcher for that cycle. Defaults to
 *   [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter.DEFAULT_TIMEOUT_SECONDS]
 *   (30s), reproducing the pre-Issue-#893-iteration-2 behaviour — the production default is
 *   unchanged; a longer budget (e.g. 90s) is a grid-only measurement value, never a production
 *   default (traffic-simulation-expert + agent-architect ruling, Issue #893).
 * @property promptVariant Which revision of the DISPATCHER system prompt
 *   [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory] assembles. Defaults to
 *   [PromptVariant.DEFAULT] ([PromptVariant.BASELINE]), the prompt PR #896 shipped, so this knob's
 *   existence changes no run that does not ask to be changed. Unlike every other knob here the
 *   value is an enum rather than a number, so an unrecognised name is the realistic failure mode:
 *   it is handled exactly like an unparseable number — WARN, then the default — because losing an
 *   unattended sweep to a typo would cost far more than the one mis-labelled measurement that a
 *   hard failure would prevent.
 * @property circuitBreakerFailureThreshold Consecutive LLM cycle failures (timeout or exception,
 *   after any retry) before [cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker] opens
 *   and further cycles skip the LLM entirely until [circuitBreakerCooldownSeconds] of simulation
 *   time have passed (Issue #1058 — sustained overload). Defaults to
 *   [cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD].
 * @property circuitBreakerCooldownSeconds Simulation-time cooldown a breaker OPEN by
 *   [circuitBreakerFailureThreshold] must wait before probing recovery with one HALF_OPEN cycle.
 *   Defaults to [cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker.DEFAULT_COOLDOWN_SECONDS].
 *   A non-finite value (`Infinity` via a -D flag parses but passes the range check) is rejected like
 *   any malformed value — WARN and the default — because an infinite cooldown would wedge the
 *   breaker OPEN with no probe, ever.
 * @property idleBoundSimSeconds The idle bound of the run watchdog's idle-work trigger (Issue #1485, trigger 2),
 *   in simulated seconds: a run in which some train has actionable work and no command is carried out for
 *   longer ends as `DISPATCHER_IDLE`. Defaults to [DEFAULT_IDLE_BOUND_SIM_SECONDS]. An LLM run takes its bound
 *   from its declared model profile ([DispatcherModelProfile], Issue #1587), where the same `-D` flag still wins;
 *   this value is the running side of a replay header check whose recording carries no bound. A non-positive or
 *   non-finite value is rejected like any malformed value.
 * @property watchdogEngineLiveness Whether the run watchdog's engine-liveness trigger (Issue #1485, trigger 1) is
 *   armed; the off switch exists for debugger sessions, where a breakpoint freezes simulated time.
 * @property watchdogMargin Factor on the run's pace in trigger 1's budget (ruling R1: 1.5).
 * @property watchdogFloorSeconds Fixed wall-time allowance of trigger 1's budget (ruling R1: 120 s).
 * @property watchdogFloorSecondsPerSimSecond Wall-time allowance per simulated second of trigger 1's budget (ruling
 *   R1: 0.05 s).
 * @property watchdogGraceSeconds Wall time a run cancelled by trigger 1 has to return before the minimal run JSON
 *   is written and the process exits with code 3 (ruling R1: 10 s).
 *   The five watchdog defaults equal `WatchdogSettings.DEFAULT` of `:core` (pinned by `WatchdogDefaultsParityTest`);
 *   a negative or non-finite value is rejected like any malformed value.
 * @property samplingSeed The sampling seed a `JSON_PLAN` run sends as `options.seed` (Issue #1632, [PROP_SAMPLING_SEED]);
 *   `-D` only, no file tier.
 *
 * @since Issue #847 (SP2c.24 — headless N-run sweep driver and parameter grid);
 *   `inferenceTimeoutSeconds` added in Issue #893 iteration 2; `promptVariant` added in Issue #834
 *   (SP2c.11); `circuitBreakerFailureThreshold`/`circuitBreakerCooldownSeconds` added in Issue #1058
 */
data class DispatcherRunConfig(
	val model: String? = null,
	val temperature: Float? = null,
	val tickPeriodMs: Long = DEFAULT_TICK_PERIOD_MS,
	val historyN: Int = DEFAULT_HISTORY_N,
	val maxActionsPerTick: Int = DEFAULT_MAX_ACTIONS_PER_TICK,
	val runId: String? = null,
	val runsRoot: String? = null,
	val inferenceTimeoutSeconds: Long = DEFAULT_INFERENCE_TIMEOUT_SECONDS,
	val promptVariant: PromptVariant = DEFAULT_PROMPT_VARIANT,
	val circuitBreakerFailureThreshold: Int = DEFAULT_CIRCUIT_BREAKER_FAILURE_THRESHOLD,
	val circuitBreakerCooldownSeconds: Double = DEFAULT_CIRCUIT_BREAKER_COOLDOWN_SECONDS,
	val idleBoundSimSeconds: Double = DEFAULT_IDLE_BOUND_SIM_SECONDS,
	val watchdogEngineLiveness: Boolean = DEFAULT_WATCHDOG_ENGINE_LIVENESS,
	val watchdogMargin: Double = DEFAULT_WATCHDOG_MARGIN,
	val watchdogFloorSeconds: Double = DEFAULT_WATCHDOG_FLOOR_SECONDS,
	val watchdogFloorSecondsPerSimSecond: Double = DEFAULT_WATCHDOG_FLOOR_SECONDS_PER_SIM_SECOND,
	val watchdogGraceSeconds: Double = DEFAULT_WATCHDOG_GRACE_SECONDS,
	val samplingSeed: Long = DEFAULT_SAMPLING_SEED
) {
	init {
		require(tickPeriodMs >= 0) { "tickPeriodMs must be >= 0, was $tickPeriodMs" }
		require(historyN >= 0) { "historyN must be >= 0, was $historyN" }
		require(maxActionsPerTick >= 1) { "maxActionsPerTick must be >= 1, was $maxActionsPerTick" }
		require(inferenceTimeoutSeconds >= 1) {
			"inferenceTimeoutSeconds must be >= 1, was $inferenceTimeoutSeconds"
		}
		require(circuitBreakerFailureThreshold >= 1) {
			"circuitBreakerFailureThreshold must be >= 1, was $circuitBreakerFailureThreshold"
		}
		require(circuitBreakerCooldownSeconds > 0 && circuitBreakerCooldownSeconds.isFinite()) {
			"circuitBreakerCooldownSeconds must be > 0 and finite, was $circuitBreakerCooldownSeconds"
		}
		require(idleBoundSimSeconds > 0 && idleBoundSimSeconds.isFinite()) {
			"idleBoundSimSeconds must be > 0 and finite, was $idleBoundSimSeconds"
		}
		// The watchdog values are checked by WatchdogSettings itself.
		watchdogSettings()
	}

	/** The engine-liveness trigger's settings of this configuration (Issue #1485), for the run harness. */
	fun watchdogSettings(): WatchdogSettings =
		WatchdogSettings(
			engineLiveness = watchdogEngineLiveness,
			margin = watchdogMargin,
			floorSeconds = watchdogFloorSeconds,
			floorSecondsPerSimSecond = watchdogFloorSecondsPerSimSecond,
			graceSeconds = watchdogGraceSeconds
		)

	companion object {
		/** Property-name prefix for every knob this class reads. */
		const val PREFIX: String = "interlocksim.dispatcher."

		const val PROP_MODEL: String = "${PREFIX}model"
		const val PROP_TEMPERATURE: String = "${PREFIX}temperature"
		const val PROP_TICK_PERIOD_MS: String = "${PREFIX}tickPeriodMs"
		const val PROP_HISTORY_N: String = "${PREFIX}historyN"
		const val PROP_MAX_ACTIONS_PER_TICK: String = "${PREFIX}maxActionsPerTick"
		const val PROP_RUN_ID: String = "${PREFIX}runId"
		const val PROP_RUNS_ROOT: String = "${PREFIX}runsRoot"
		const val PROP_INFERENCE_TIMEOUT_SECONDS: String = "${PREFIX}inferenceTimeoutSeconds"
		const val PROP_PROMPT_VARIANT: String = "${PREFIX}promptVariant"
		const val PROP_CIRCUIT_BREAKER_FAILURE_THRESHOLD: String = "${PREFIX}circuitBreakerFailureThreshold"
		const val PROP_CIRCUIT_BREAKER_COOLDOWN_SECONDS: String = "${PREFIX}circuitBreakerCooldownSeconds"
		const val PROP_IDLE_BOUND_SIM_SECONDS: String = "${PREFIX}idleBoundSimSeconds"
		const val PROP_WATCHDOG_ENGINE_LIVENESS: String = "${PREFIX}watchdogEngineLiveness"
		const val PROP_WATCHDOG_MARGIN: String = "${PREFIX}watchdogMargin"
		const val PROP_WATCHDOG_FLOOR_SECONDS: String = "${PREFIX}watchdogFloorSeconds"
		const val PROP_WATCHDOG_FLOOR_SECONDS_PER_SIM_SECOND: String = "${PREFIX}watchdogFloorSecondsPerSimSecond"
		const val PROP_WATCHDOG_GRACE_SECONDS: String = "${PREFIX}watchdogGraceSeconds"

		/**
		 * The sampling seed of the JSON-plan mode (Issue #1632): sent as `options.seed` on every request of a
		 * `JSON_PLAN` run and recorded as the run JSON's `params.seed`. A run value, not a model value: the tool-calling
		 * mode cannot send a seed (pinned Koog), so it ignores this one and records `null`.
		 */
		const val PROP_SAMPLING_SEED: String = "${PREFIX}samplingSeed"

		/** The code tier of [samplingSeed] (Issue #1632). */
		const val DEFAULT_SAMPLING_SEED: Long = 42L

		/**
		 * No enforced spacing. The snapshot signal already paces the driver at one cycle per
		 * control step, and at the measured 10–25 s inference latency an imposed period below p95
		 * latency changes nothing — so the default must not pretend to.
		 */
		const val DEFAULT_TICK_PERIOD_MS: Long = 0L

		/** Matches [cz.vutbr.fit.interlockSim.dispatcher.agents.TickRingBuffer]'s own default (C5: "N = 3 to start"). */
		const val DEFAULT_HISTORY_N: Int = 3

		/** Matches [ActionValidator]'s default and §5.5's "0–3 actions per step". */
		const val DEFAULT_MAX_ACTIONS_PER_TICK: Int = 3

		/**
		 * Matches [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter.DEFAULT_TIMEOUT_SECONDS].
		 * The production default is unchanged by Issue #893 iteration 2 — only the sweep grid may
		 * override it, per the traffic-simulation-expert + agent-architect ruling.
		 */
		const val DEFAULT_INFERENCE_TIMEOUT_SECONDS: Long = 30L

		/**
		 * Delegates to [PromptVariant.DEFAULT] rather than naming a variant here, so there is one
		 * place in the codebase that decides which prompt an unconfigured run gets — see that
		 * constant's KDoc for why flipping it is a measurement decision.
		 */
		val DEFAULT_PROMPT_VARIANT: PromptVariant = PromptVariant.DEFAULT

		/** Matches [cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD]. */
		const val DEFAULT_CIRCUIT_BREAKER_FAILURE_THRESHOLD: Int =
			cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD

		/** Matches [cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS] (Issue #1485, ruling R2). */
		const val DEFAULT_IDLE_BOUND_SIM_SECONDS: Double =
			cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS

		/** Matches [WatchdogSettings.DEFAULT_ENGINE_LIVENESS] (Issue #1485, ruling R4). */
		const val DEFAULT_WATCHDOG_ENGINE_LIVENESS: Boolean = WatchdogSettings.DEFAULT_ENGINE_LIVENESS

		/** Matches [WatchdogSettings.DEFAULT_MARGIN] (Issue #1485, ruling R1). */
		const val DEFAULT_WATCHDOG_MARGIN: Double = WatchdogSettings.DEFAULT_MARGIN

		/** Matches [WatchdogSettings.DEFAULT_FLOOR_SECONDS] (Issue #1485, ruling R1). */
		const val DEFAULT_WATCHDOG_FLOOR_SECONDS: Double = WatchdogSettings.DEFAULT_FLOOR_SECONDS

		/** Matches [WatchdogSettings.DEFAULT_FLOOR_SECONDS_PER_SIM_SECOND] (Issue #1485, ruling R1). */
		const val DEFAULT_WATCHDOG_FLOOR_SECONDS_PER_SIM_SECOND: Double =
			WatchdogSettings.DEFAULT_FLOOR_SECONDS_PER_SIM_SECOND

		/** Matches [WatchdogSettings.DEFAULT_GRACE_SECONDS] (Issue #1485, ruling R1). */
		const val DEFAULT_WATCHDOG_GRACE_SECONDS: Double = WatchdogSettings.DEFAULT_GRACE_SECONDS

		/** Matches [cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker.DEFAULT_COOLDOWN_SECONDS]. */
		const val DEFAULT_CIRCUIT_BREAKER_COOLDOWN_SECONDS: Double =
			cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker.DEFAULT_COOLDOWN_SECONDS

		/**
		 * Reads the configuration from JVM system properties, falling back to the committed
		 * properties resource and then to the code constant — see this class's KDoc
		 * "Configuration precedence" section.
		 *
		 * @param fileProperties Committed-resource lookup, defaulting to
		 *   [DispatcherDefaultsResource.shipped]. Injectable so tests can pin the file tier without
		 *   depending on the real classpath resource's contents.
		 * @param properties System property lookup, defaulting to [System.getProperty]. Injectable
		 *   so tests do not have to mutate global JVM state. Kept as the last parameter so existing
		 *   single-trailing-lambda call sites (`fromProperties { ... }`) keep binding to this one.
		 */
		fun fromProperties(
			fileProperties: (String) -> String? = { key -> DispatcherDefaultsResource.shipped.lookup(key) },
			properties: (String) -> String? = System::getProperty
		): DispatcherRunConfig =
			DispatcherRunConfig(
				model = properties(PROP_MODEL)?.takeIf { it.isNotBlank() },
				temperature = parseOrDefault(properties(PROP_TEMPERATURE), PROP_TEMPERATURE, null, String::toFloatOrNull),
				tickPeriodMs =
					parseOrDefault(
						resolveRaw(PROP_TICK_PERIOD_MS, properties, fileProperties),
						PROP_TICK_PERIOD_MS,
						DEFAULT_TICK_PERIOD_MS
					) { it.toLongOrNull()?.takeIf { parsed -> parsed >= 0 } },
				historyN =
					parseOrDefault(
						resolveRaw(PROP_HISTORY_N, properties, fileProperties),
						PROP_HISTORY_N,
						DEFAULT_HISTORY_N
					) { it.toIntOrNull()?.takeIf { parsed -> parsed >= 0 } },
				maxActionsPerTick =
					parseOrDefault(
						resolveRaw(PROP_MAX_ACTIONS_PER_TICK, properties, fileProperties),
						PROP_MAX_ACTIONS_PER_TICK,
						DEFAULT_MAX_ACTIONS_PER_TICK
					) { it.toIntOrNull()?.takeIf { parsed -> parsed >= 1 } },
				runId = properties(PROP_RUN_ID)?.takeIf { it.isNotBlank() },
				runsRoot = properties(PROP_RUNS_ROOT)?.takeIf { it.isNotBlank() },
				inferenceTimeoutSeconds =
					parseOrDefault(
						resolveRaw(PROP_INFERENCE_TIMEOUT_SECONDS, properties, fileProperties),
						PROP_INFERENCE_TIMEOUT_SECONDS,
						DEFAULT_INFERENCE_TIMEOUT_SECONDS
					) { it.toLongOrNull()?.takeIf { parsed -> parsed >= 1 } },
				promptVariant =
					parseOrDefault(
						resolveRaw(PROP_PROMPT_VARIANT, properties, fileProperties),
						PROP_PROMPT_VARIANT,
						DEFAULT_PROMPT_VARIANT,
						PromptVariant::parse
					),
				circuitBreakerFailureThreshold =
					parseOrDefault(
						resolveRaw(PROP_CIRCUIT_BREAKER_FAILURE_THRESHOLD, properties, fileProperties),
						PROP_CIRCUIT_BREAKER_FAILURE_THRESHOLD,
						DEFAULT_CIRCUIT_BREAKER_FAILURE_THRESHOLD
					) { it.toIntOrNull()?.takeIf { parsed -> parsed >= 1 } },
				circuitBreakerCooldownSeconds =
					parseOrDefault(
						resolveRaw(PROP_CIRCUIT_BREAKER_COOLDOWN_SECONDS, properties, fileProperties),
						PROP_CIRCUIT_BREAKER_COOLDOWN_SECONDS,
						DEFAULT_CIRCUIT_BREAKER_COOLDOWN_SECONDS
					) { it.toDoubleOrNull()?.takeIf { parsed -> parsed > 0 && parsed.isFinite() } },
				idleBoundSimSeconds =
					parseOrDefault(
						resolveRaw(PROP_IDLE_BOUND_SIM_SECONDS, properties, fileProperties),
						PROP_IDLE_BOUND_SIM_SECONDS,
						DEFAULT_IDLE_BOUND_SIM_SECONDS
					) { it.toDoubleOrNull()?.takeIf { parsed -> parsed > 0 && parsed.isFinite() } },
				watchdogEngineLiveness =
					parseOrDefault(
						resolveRaw(PROP_WATCHDOG_ENGINE_LIVENESS, properties, fileProperties),
						PROP_WATCHDOG_ENGINE_LIVENESS,
						DEFAULT_WATCHDOG_ENGINE_LIVENESS
					) { it.trim().toBooleanStrictOrNull() },
				watchdogMargin = nonNegative(PROP_WATCHDOG_MARGIN, DEFAULT_WATCHDOG_MARGIN, properties, fileProperties),
				watchdogFloorSeconds =
					nonNegative(PROP_WATCHDOG_FLOOR_SECONDS, DEFAULT_WATCHDOG_FLOOR_SECONDS, properties, fileProperties),
				watchdogFloorSecondsPerSimSecond =
					nonNegative(
						PROP_WATCHDOG_FLOOR_SECONDS_PER_SIM_SECOND,
						DEFAULT_WATCHDOG_FLOOR_SECONDS_PER_SIM_SECOND,
						properties,
						fileProperties
					),
				watchdogGraceSeconds =
					nonNegative(PROP_WATCHDOG_GRACE_SECONDS, DEFAULT_WATCHDOG_GRACE_SECONDS, properties, fileProperties),
				samplingSeed =
					parseOrDefault(properties(PROP_SAMPLING_SEED), PROP_SAMPLING_SEED, DEFAULT_SAMPLING_SEED, String::toLongOrNull)
			)

		/** A non-negative, finite double setting of the precedence chain; anything else falls back to [fallback]. */
		private fun nonNegative(
			propertyName: String,
			fallback: Double,
			properties: (String) -> String?,
			fileProperties: (String) -> String?
		): Double =
			parseOrDefault(resolveRaw(propertyName, properties, fileProperties), propertyName, fallback) {
				it.toDoubleOrNull()?.takeIf { parsed -> parsed >= 0 && parsed.isFinite() }
			}

		/**
		 * Resolves the raw string for [propertyName]: the system property if present and
		 * non-blank, otherwise the committed-file value if present and non-blank, otherwise `null`
		 * (meaning "use the code constant", handled by [parseOrDefault]).
		 */
		private fun resolveRaw(
			propertyName: String,
			properties: (String) -> String?,
			fileProperties: (String) -> String?
		): String? =
			properties(propertyName)?.takeIf { it.isNotBlank() }
				?: fileProperties(propertyName)?.takeIf { it.isNotBlank() }

		private fun <T> parseOrDefault(
			raw: String?,
			propertyName: String,
			fallback: T,
			parse: (String) -> T?
		): T {
			if (raw.isNullOrBlank()) return fallback
			val parsed = parse(raw)
			if (parsed == null) {
				logger.warn { "Ignoring unparseable $propertyName='$raw'; using $fallback" }
				return fallback
			}
			return parsed
		}
	}
}
