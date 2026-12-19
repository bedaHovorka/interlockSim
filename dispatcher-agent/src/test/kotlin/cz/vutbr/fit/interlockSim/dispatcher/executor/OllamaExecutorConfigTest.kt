/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.executor

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import java.io.ByteArrayInputStream
import java.time.Duration

/**
 * Unit tests for [OllamaExecutorConfig] (SP1.3 skeleton, Issue #548).
 *
 * Tests configuration validation and factory methods.
 *
 * [OllamaPrewarmExtension] preloads the configured Ollama model once (via `@BeforeAll`) so
 * the single `@Tag("ollama-test")` proof-of-connection test does not compete with model-load
 * latency (Issue #815).
 *
 * @since Issue #548 (SP1.3 — Goal 10)
 */
@ExtendWith(OllamaPrewarmExtension::class)
class OllamaExecutorConfigTest {
	@Test
	fun `default config uses standard defaults`() {
		// Pins the committed-file tier to the default profile id explicitly (#834 fix-round-1 review finding),
		// independent of the shipped file's contents. Since Issue #1633 there is no code-constant tier: the values
		// are the default profile's, and these literals pin that they are today's values (the request body of the
		// default profile stays byte-equal).
		val config = OllamaExecutorConfig.default(fileProperties = DEFAULT_PROFILE_FILE)

		assertThat(config.ollamaEndpoint).isEqualTo("http://localhost:11434")
		assertThat(config.modelName).isEqualTo("qwen2.5:7b-instruct")
		assertThat(config.temperature).isEqualTo(0.28f)
		assertThat(config.topP).isEqualTo(0.9f)
		assertThat(config.maxTokens).isEqualTo(1024)
		assertThat(config.inferenceTimeout).isEqualTo(Duration.ofSeconds(30))
		assertThat(config.retryAttempts).isEqualTo(3)
		assertThat(config.maxAgentIterations).isEqualTo(20)
		// SP2c.27 (Issue #850): right-sized from 32,768 to 16,384 — see
		// OllamaExecutorConfig.contextWindowTokens KDoc for the measured rationale.
		assertThat(config.contextWindowTokens).isEqualTo(16_384L)
	}

	@Test
	fun `default config falls back to standard endpoint when OLLAMA_BASE_URL is absent`() {
		val config = OllamaExecutorConfig.default(env = emptyMap())

		assertThat(config.ollamaEndpoint).isEqualTo("http://localhost:11434")
	}

	@Test
	fun `default config falls back to standard endpoint when OLLAMA_BASE_URL is blank`() {
		val config = OllamaExecutorConfig.default(env = mapOf("OLLAMA_BASE_URL" to "   "))

		assertThat(config.ollamaEndpoint).isEqualTo("http://localhost:11434")
	}

	@Test
	fun `default config uses OLLAMA_BASE_URL override when present`() {
		val config = OllamaExecutorConfig.default(env = mapOf("OLLAMA_BASE_URL" to "http://host.docker.internal:11434"))

		assertThat(config.ollamaEndpoint).isEqualTo("http://host.docker.internal:11434")
	}

	@Test
	@DisplayName("#1633 thread 1: the endpoint reader reads only OLLAMA_BASE_URL, with the standard default")
	fun endpointReadsOnlyTheEnvironment() {
		assertThat(OllamaExecutorConfig.endpoint(env = emptyMap())).isEqualTo("http://localhost:11434")
		assertThat(OllamaExecutorConfig.endpoint(env = mapOf("OLLAMA_BASE_URL" to "  "))).isEqualTo("http://localhost:11434")
		assertThat(OllamaExecutorConfig.endpoint(env = mapOf("OLLAMA_BASE_URL" to "http://h:1")))
			.isEqualTo("http://h:1")
	}

	@Test
	@DisplayName("#1633 thread 1: the endpoint needs no profile, where default() fails on a file with no profile id")
	fun endpointNeedsNoProfile() {
		val env = mapOf("OLLAMA_BASE_URL" to "http://h:1")

		assertFailure { OllamaExecutorConfig.default(env = env, fileProperties = { null }) }
			.isInstanceOf(IllegalStateException::class)
		assertThat(OllamaExecutorConfig.endpoint(env)).isEqualTo("http://h:1")
	}

	@Test
	fun `local testing config is the default profile's when no profile property is set`() {
		// Issue #1633: the ollama-test model comes from one property (-Dinterlocksim.dispatcher.profile); unset, the
		// default profile, with its own inference timeout (the old fixed 10 s was a model-dependent code constant).
		val config = OllamaExecutorConfig.forLocalTesting(properties = { null })

		assertThat(config.inferenceTimeout).isEqualTo(Duration.ofSeconds(30))
		assertThat(config.modelName).isEqualTo("qwen2.5:7b-instruct")
	}

	@Test
	fun `custom config validates temperature range`() {
		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(temperature = -0.1f)
		}

		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(temperature = 1.1f)
		}

		// Edge cases should be accepted
		val config1 = OllamaExecutorConfig(temperature = 0.0f)
		val config2 = OllamaExecutorConfig(temperature = 1.0f)
		assertThat(config1.temperature).isEqualTo(0.0f)
		assertThat(config2.temperature).isEqualTo(1.0f)
	}

	@Test
	fun `custom config validates topP range`() {
		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(topP = 1.5f)
		}

		val config = OllamaExecutorConfig(topP = 0.95f)
		assertThat(config.topP).isEqualTo(0.95f)
	}

	@Test
	fun `custom config validates maxTokens positive`() {
		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(maxTokens = 0)
		}

		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(maxTokens = -1)
		}

		val config = OllamaExecutorConfig(maxTokens = 2048)
		assertThat(config.maxTokens).isGreaterThan(0)
	}

	@Test
	fun `custom config validates maxAgentIterations positive`() {
		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(maxAgentIterations = 0)
		}

		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(maxAgentIterations = -1)
		}

		val config = OllamaExecutorConfig(maxAgentIterations = 3)
		assertThat(config.maxAgentIterations).isEqualTo(3)
	}

	/**
	 * Regression test for the context-window truncation fix (SP2b.9, Issue #566): Koog's default
	 * `ContextWindowStrategy.None` never sends `num_ctx`, which makes Ollama fall back to a hard
	 * 2048-token window — too small for the SP2b.8 static-topology system prompt.
	 * [OllamaSimpleExecutor] wires [contextWindowTokens] into
	 * `ContextWindowStrategy.Companion.Fixed`; this test locks in the validated positive value and
	 * default this project relies on for that fix.
	 */
	@Test
	fun `custom config validates contextWindowTokens positive`() {
		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(contextWindowTokens = 0)
		}

		assertThrows<IllegalArgumentException> {
			OllamaExecutorConfig(contextWindowTokens = -1)
		}

		val config = OllamaExecutorConfig(contextWindowTokens = 16_384)
		assertThat(config.contextWindowTokens).isEqualTo(16_384L)
	}

	@Test
	fun `no model-name list judges a bare tag`() {
		// Issue #1633: the deny-set ("mistral", "llama2") is gone. Whether a model calls tools is read from its
		// /api/show capabilities by the LLM run preflight of #1626 (LlmRunPreflightTest refuses a tag without
		// `tools`); a bare tag builds a config and an executor like any other.
		listOf("mistral", "llama2").forEach { tag ->
			val executor = OllamaSimpleExecutor(OllamaExecutorConfig(modelName = tag))
			try {
				assertThat(executor.getExecutor()).isNotNull()
			} finally {
				executor.close()
			}
		}
	}

	@Test
	fun `version-pinned tags build a config with the tag as given`() {
		listOf("mistral:7b-instruct-v0.3", "llama3.1:8b", "qwen2.5:7b-instruct").forEach { tag ->
			assertThat(OllamaExecutorConfig(modelName = tag).modelName).isEqualTo(tag)
		}
	}

	/**
	 * Proof-of-connection check against a real local Ollama instance (SP1.3, Issue #548).
	 *
	 * Tagged `@Tag("ollama-test")`: `dispatcher-agent`'s `integrationTest` Gradle task
	 * probes Ollama reachability at `localhost:11434` when it runs and decides whether
	 * this tag is even selected — see `dispatcher-agent/build.gradle.kts`. Locally, an
	 * unreachable Ollama fails the build outright (start it via `ollama serve` or
	 * `docker compose up -d ollama`); in CI it logs a `WARN` and this tag is excluded.
	 * Because Gradle already gates inclusion on reachability, this test body asserts
	 * success directly rather than skipping again at the JUnit level.
	 *
	 * @since Issue #548 (SP1.3 — Goal 10)
	 */
	@Test
	@Tag("ollama-test")
	fun `local Ollama has the configured tool-capable model pulled`() =
		runBlocking {
			val result = OllamaConnectivityChecker.check(OllamaExecutorConfig.forLocalTesting())

			assertThat(result).isEqualTo(OllamaConnectivityResult.Available)
		}

	// SP2b.9 review follow-up (PR #811 Minor #3): noOpSettingWarnings surfaces settings that have
	// no effect under the pinned Koog version (1.1.1) — maxTokens and topP are not forwarded to
	// Ollama. A maintainer tuning either expects a behavior change; these tests pin the
	// one-time startup diagnostic so the silence is not mistaken for the setting taking effect.

	@Test
	fun `noOpSettingWarnings is empty for the default config`() {
		assertThat(OllamaExecutorConfig.default().noOpSettingWarnings()).isEmpty()
	}

	@Test
	fun `noOpSettingWarnings flags a non-default maxTokens`() {
		val warnings = OllamaExecutorConfig(maxTokens = 2048).noOpSettingWarnings()

		assertThat(warnings).hasSize(1)
		assertThat(warnings[0]).contains("maxTokens=2048")
		assertThat(warnings[0]).contains("no effect")
	}

	@Test
	fun `noOpSettingWarnings flags a non-default topP`() {
		val warnings = OllamaExecutorConfig(topP = 0.8f).noOpSettingWarnings()

		assertThat(warnings).hasSize(1)
		assertThat(warnings[0]).contains("topP=0.8")
		assertThat(warnings[0]).contains("no effect")
	}

	@Test
	fun `noOpSettingWarnings flags both when both are non-default`() {
		val warnings = OllamaExecutorConfig(maxTokens = 2048, topP = 0.8f).noOpSettingWarnings()

		assertThat(warnings).hasSize(2)
	}

	// #834 (SP2c.11) committed-file tier, since Issue #1633 the default profile id. Mirrors DispatcherRunConfigTest's
	// injectable-seam pattern, so none of these touch the real classpath resource except the regression-lock test.

	@Test
	@DisplayName("#1633: the committed-file default profile id picks the model and its temperature")
	fun fileDefaultProfilePicksModelAndTemperature() {
		val config =
			OllamaExecutorConfig.default(
				fileProperties = {
					when (it) {
						DispatcherModelProfiles.PROP_DEFAULT_PROFILE -> "thinkingcap-qwen-dispatcher"
						DispatcherRunConfig.PROP_TEMPERATURE -> "0.5"
						else -> null
					}
				}
			)

		assertThat(config.modelName).isEqualTo("thinkingcap-qwen-dispatcher:latest")
		assertThat(config.temperature, name = "the profile's, a file temperature is not read").isEqualTo(1.0f)
	}

	@Test
	@DisplayName("#1633: default() takes the tool mode of the default profile the committed file names")
	fun defaultTakesTheDefaultProfilesToolMode() {
		val profiles =
			DispatcherModelProfiles.load(
				ByteArrayInputStream(
					"native.tag=acme-native:1b\nnative.toolMode=${ToolMode.NATIVE_TOOL_RESULTS.name}\n".toByteArray()
				)
			)

		val config =
			OllamaExecutorConfig.default(
				fileProperties = { if (it == DispatcherModelProfiles.PROP_DEFAULT_PROFILE) "native" else null },
				profiles = profiles
			)

		assertThat(config.modelName).isEqualTo("acme-native:1b")
		assertThat(config.toolMode).isEqualTo(ToolMode.NATIVE_TOOL_RESULTS)
	}

	@Test
	@DisplayName("#1633: an absent committed file fails loading, with no code-constant model")
	fun absentFileFailsLoading() {
		assertFailure { OllamaExecutorConfig.default(fileProperties = { null }) }
			.isInstanceOf(IllegalStateException::class)
	}

	@Test
	@DisplayName("#1633: a committed-file temperature is not read; the default profile's applies")
	fun fileTemperatureIsNotRead() {
		val config =
			OllamaExecutorConfig.default(
				fileProperties = { if (it == DispatcherRunConfig.PROP_TEMPERATURE) "warm" else DEFAULT_PROFILE_FILE(it) }
			)

		assertThat(config.temperature).isEqualTo(0.28f)
	}

	@Test
	@DisplayName(
		"#834 regression lock: the shipped properties file yields exactly today's compiled modelName/temperature"
	)
	fun shippedFileYieldsTodaysDefaults() {
		// No env, no injected file map: exercises the real classpath resource end to end. #834
		// Task 6 must not change any default's value.
		val config = OllamaExecutorConfig.default()

		assertThat(config.modelName).isEqualTo("qwen2.5:7b-instruct")
		assertThat(config.temperature).isEqualTo(0.28f)
	}

	private companion object {
		/** A committed file that names the shipped default profile id and nothing else. */
		val DEFAULT_PROFILE_FILE: (String) -> String? =
			{ if (it == DispatcherModelProfiles.PROP_DEFAULT_PROFILE) "qwen25-7b-instruct" else null }
	}
}
