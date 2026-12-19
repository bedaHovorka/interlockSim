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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * The default model is a profile id of `dispatcher-defaults.properties`, never a model name in code (Issue #1633,
 * ruling F2): the tag comes from that profile, a missing or unknown id fails loading, and the `-D` model/profile
 * precedence of [DispatcherModelProfiles.resolve] is unchanged.
 */
@DisplayName("The default model profile comes from the defaults file (Issue #1633)")
class DefaultModelProfileTest {
	private fun file(vararg entries: Pair<String, String>): (String) -> String? = mapOf(*entries)::get

	@Test
	fun `the shipped defaults file names the default profile id`() {
		assertThat(DispatcherDefaultsResource.shipped.lookup(DispatcherModelProfiles.PROP_DEFAULT_PROFILE))
			.isEqualTo(DEFAULT_PROFILE)
		assertThat(DispatcherModelProfiles.shipped.defaultProfile().id).isEqualTo(DEFAULT_PROFILE)
	}

	@Test
	fun `the default profile id picks the profile, and the executor's model is its tag`() {
		val thinkingCap = file(DispatcherModelProfiles.PROP_DEFAULT_PROFILE to THINKING_CAP)

		assertThat(DispatcherModelProfiles.shipped.defaultProfile(thinkingCap).id).isEqualTo(THINKING_CAP)
		assertThat(OllamaExecutorConfig.default(env = emptyMap(), fileProperties = thinkingCap).modelName)
			.isEqualTo("thinkingcap-qwen-dispatcher:latest")
	}

	@Test
	fun `a defaults file without the key fails loading`() {
		assertFailure { DispatcherModelProfiles.shipped.defaultProfile(file()) }
			.isInstanceOf(IllegalStateException::class)
			.messageContains(DispatcherModelProfiles.PROP_DEFAULT_PROFILE)
	}

	@Test
	fun `an unknown default profile id fails loading`() {
		assertFailure {
			OllamaExecutorConfig.default(fileProperties = file(DispatcherModelProfiles.PROP_DEFAULT_PROFILE to "nope"))
		}.isInstanceOf(IllegalStateException::class).messageContains("nope")
	}

	@Test
	fun `the -D model still wins over the default profile, and an unknown -D tag still fails`() {
		val defaultTag = DispatcherModelProfiles.shipped.defaultProfile().tag
		val dModel = mapOf(DispatcherRunConfig.PROP_MODEL to "thinkingcap-qwen-dispatcher:latest")
		assertThat(DispatcherModelProfiles.shipped.resolve(defaultTag, dModel::get).id).isEqualTo(THINKING_CAP)

		val unknown = mapOf(DispatcherRunConfig.PROP_MODEL to "acme-unknown:1b")
		assertFailure { DispatcherModelProfiles.shipped.resolve(defaultTag, unknown::get) }
			.isInstanceOf(IllegalStateException::class)
	}

	@Test
	fun `the executor's code defaults are the default profile's values`() {
		val profile = DispatcherModelProfiles.shipped.defaultProfile()
		val config = OllamaExecutorConfig(ollamaEndpoint = "http://127.0.0.1:1")

		assertThat(config.modelName).isEqualTo(profile.tag)
		assertThat(config.temperature).isEqualTo(profile.temperature)
		assertThat(config.contextWindowTokens).isEqualTo(profile.numCtx)
		assertThat(config.maxAgentIterations).isEqualTo(profile.maxAgentIterations)
		assertThat(config.inferenceTimeout).isEqualTo(Duration.ofSeconds(profile.inferenceTimeoutSeconds))
		assertThat(config.think).isEqualTo(profile.think)
	}

	@Test
	fun `the ollama-test model comes from the one profile property, the default profile when it is unset`() {
		val unset = OllamaExecutorConfig.forLocalTesting(properties = { null })
		assertThat(unset.modelName).isEqualTo(DispatcherModelProfiles.shipped.defaultProfile().derivedTag)

		val flags = mapOf(DispatcherModelProfiles.PROP_PROFILE to THINKING_CAP)
		val thinkingCap = OllamaExecutorConfig.forLocalTesting(properties = flags::get)
		assertThat(thinkingCap.modelName).isEqualTo("thinkingcap-qwen-dispatcher:latest")
		assertThat(thinkingCap.think).isEqualTo(true)
	}

	private companion object {
		const val DEFAULT_PROFILE = "qwen25-7b-instruct"
		const val THINKING_CAP = "thinkingcap-qwen-dispatcher"
	}
}
