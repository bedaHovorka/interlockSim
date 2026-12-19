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
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.hasMessage
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Duration
import ch.qos.logback.classic.Logger as LogbackLogger

@DisplayName("The shipped model profiles and their resolution (Issue #1587)")
class DispatcherModelProfilesTest {
	private val shipped = DispatcherModelProfiles.shipped
	private val noFlags: (String) -> String? = { null }

	private fun flags(vararg pairs: Pair<String, String>): (String) -> String? = pairs.toMap()::get

	private fun load(text: String): DispatcherModelProfiles = DispatcherModelProfiles.load(text.byteInputStream())

	@Test
	fun `the default profile equals the values the dispatcher shipped before the profile, one by one`() {
		val profile = shipped.resolve(DEFAULT_TAG, noFlags)
		val executor = OllamaExecutorConfig()

		assertThat(profile.id).isEqualTo("qwen25-7b-instruct")
		assertThat(profile.tag).isEqualTo(DEFAULT_TAG)
		assertThat(profile.derivedTag).isEqualTo(executor.modelName)
		assertThat(profile.expectedModelfileSha256).isNull()
		assertThat(profile.expectedNumPredict).isNull()
		assertThat(profile.think).isNull()
		assertThat(profile.numCtx).isEqualTo(executor.contextWindowTokens)
		assertThat(profile.temperature).isEqualTo(0.28f)
		assertThat(profile.toolMode).isEqualTo(ToolMode.INLINED_TOOL_CALLS)
		assertThat(profile.promptVariant).isEqualTo(PromptVariant.REVISED)
		assertThat(profile.inferenceTimeoutSeconds).isEqualTo(30L)
		assertThat(profile.maxAgentIterations).isEqualTo(executor.maxAgentIterations)
		assertThat(profile.maxActionsPerTick).isEqualTo(3)
		assertThat(profile.circuitBreakerFailureThreshold).isEqualTo(3)
		assertThat(profile.circuitBreakerCooldownSeconds).isEqualTo(60.0)
		assertThat(profile.idleBoundSimSeconds).isEqualTo(300.0)
		assertThat(profile.provisional).isFalse()
		assertThat(profile.overrides).isEmpty()
		assertThat(executor.forProfile(profile)).isEqualTo(executor)
	}

	@Test
	fun `the ThinkingCap profile is provisional with temperature 1, think, num_predict 8192, lead 45 s and 330 s`() {
		val profile = shipped.resolve(DEFAULT_TAG, flags(DispatcherRunConfig.PROP_MODEL to THINKING_CAP_TAG))

		assertThat(profile.id).isEqualTo("thinkingcap-qwen-dispatcher")
		assertThat(profile.derivedTag).isEqualTo(THINKING_CAP_TAG)
		assertThat(profile.temperature).isEqualTo(1.0f)
		assertThat(profile.think).isEqualTo(true)
		assertThat(profile.numCtx).isEqualTo(16_384L)
		assertThat(profile.expectedNumPredict).isEqualTo(8192)
		assertThat(profile.warningLeadTimeSimSeconds).isEqualTo(45.0)
		assertThat(profile.inferenceTimeoutSeconds).isEqualTo(330L)
		assertThat(profile.provisional).isTrue()
		// Issue #1639: the provisional ThinkingCap profile runs the V2 prompt and its eight tools.
		assertThat(profile.promptVariant).isEqualTo(PromptVariant.V2)
		assertThat(profile.promptVariant.toolSurface).isEqualTo(ToolSurface.V2)
	}

	@Test
	fun `the ThinkingCap timeout keeps the rule num_predict over decode rate below the deadline`() {
		val profile = checkNotNull(shipped.byId("thinkingcap-qwen-dispatcher"))
		val censusDecodeRateTokensPerSecond = 26.7

		assertThat(
			checkNotNull(profile.expectedNumPredict) / censusDecodeRateTokensPerSecond < profile.inferenceTimeoutSeconds
		).isTrue()
	}

	@Test
	fun `every shipped lead time is below the route TTL`() {
		shipped.profiles.values.forEach { profile ->
			profile.warningLeadTimeSimSeconds?.let { assertThat(it < DispatcherModelProfiles.ROUTE_TTL_SIM_SECONDS).isTrue() }
		}
		assertThat(DispatcherModelProfiles.ROUTE_TTL_SIM_SECONDS).isEqualTo(60.0)
	}

	@Test
	fun `a profile whose lead time is not below the route TTL does not load`() {
		assertFailure { load("p.tag=m:1\np.warningLeadTimeSimSeconds=60\n") }
			.messageContains("not below the route TTL")
		assertThat(load("p.tag=m:1\np.warningLeadTimeSimSeconds=59.5\n").byId("p")?.warningLeadTimeSimSeconds)
			.isEqualTo(59.5)
	}

	/**
	 * Fix round 2 (Copilot thread Es, #1587): the profile checks its own every numeric value, the expected p95 cycle
	 * latency included — a NaN or Infinity load failure would be caught here, not at the first comparison.
	 */
	@Test
	fun `a p95 cycle latency that is not positive and finite does not load`() {
		val malformed = listOf("NaN", "Infinity", "-1")
		malformed.forEach { value ->
			assertFailure { load("p.tag=m:1\np.expectedP95CycleLatencySeconds=$value\n") }
				.messageContains("Profile 'p': expectedP95CycleLatencySeconds must be > 0 and finite")
		}
		assertThat(load("p.tag=m:1\np.expectedP95CycleLatencySeconds=12\n").byId("p")?.expectedP95CycleLatencySeconds)
			.isEqualTo(12.0)
	}

	/**
	 * Fix round 2 (Copilot thread E_, #1587): `expectedNumPredict` maps to a Modelfile `num_predict` that Ollama
	 * reports, and `ModelfileHashSource.numPredictOf` reads only a positive one there — `0` and `-1` are Ollama's
	 * "no cap", so a profile could never match against them.
	 */
	@Test
	fun `a num_predict that is not positive does not load and its omission is the no-cap form`() {
		assertFailure { load("p.tag=m:1\np.expectedNumPredict=0\n") }
			.messageContains("Profile 'p': expectedNumPredict must be > 0 or omitted; 'no cap' is an omitted key")
		assertFailure { load("p.tag=m:1\np.expectedNumPredict=-1\n") }
			.messageContains("Profile 'p': expectedNumPredict must be > 0 or omitted; 'no cap' is an omitted key")
		assertThat(load("p.tag=m:1\n").byId("p")?.expectedNumPredict, name = "the omitted key").isNull()
	}

	/**
	 * Fix round 2 (Copilot thread E1, #1587): the loader's empty-value filter was a fallback the file never promised,
	 * so a present empty value is malformed, at the mandatory and at both optional tiers alike — never a silent
	 * default.
	 */
	@Test
	fun `a present empty value fails the load like a malformed one`() {
		assertFailure { load("p.tag=\n") }.messageContains("Profile 'p': tag is empty")
		assertFailure { load("p.tag=m:1\np.temperature=\n") }.messageContains("Profile 'p': temperature is empty")
		assertFailure { load("p.tag=m:1\np.think=\n") }.messageContains("Profile 'p': think is empty")
	}

	@Test
	fun `a -D lead time at or above the TTL loads with a warning, as an override`() {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val packageLogger = LoggerFactory.getLogger(DispatcherModelProfiles::class.java.packageName) as LogbackLogger
		packageLogger.addAppender(appender)
		val profile =
			try {
				shipped.resolve(
					DEFAULT_TAG,
					flags(
						DispatcherRunConfig.PROP_MODEL to THINKING_CAP_TAG,
						DispatcherModelProfiles.PROP_WARNING_LEAD_TIME to "90"
					)
				)
			} finally {
				packageLogger.detachAppender(appender)
			}

		assertThat(profile.warningLeadTimeSimSeconds).isEqualTo(90.0)
		assertThat(profile.overrides).containsExactly("warningLeadTimeSimSeconds")
		val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
		assertThat(warning)
			.contains("warningLeadTimeSimSeconds=90.0 is not below the route TTL of 60.0 s; a warning that early")
		assertThat(warning.contains("load"), name = "it loaded, it is not a load failure: $warning").isFalse()
	}

	@Test
	fun `the minimum paced speed is a profile value, 0_1x in both shipped profiles and by default (Issue 1618)`() {
		DispatcherModelProfiles.shipped.profiles.values.forEach { profile ->
			assertThat(profile.minimumPacedSpeed, name = profile.id).isEqualTo(0.1)
		}
		assertThat(load("p.tag=m:1\n").byId("p")?.minimumPacedSpeed).isEqualTo(0.1)
		assertThat(load("p.tag=m:1\np.minimumPacedSpeed=0.25\n").byId("p")?.minimumPacedSpeed).isEqualTo(0.25)
		assertFailure { load("p.tag=m:1\np.minimumPacedSpeed=0.05\n") }.messageContains("minimumPacedSpeed")
	}

	@Test
	fun `a profile with the native tool mode loads, reaches the executor config and the run record (Issue 1638)`() {
		val profile = checkNotNull(load("p.tag=m:1\np.toolMode=NATIVE_TOOL_RESULTS\n").byId("p"))

		assertThat(profile.toolMode).isEqualTo(ToolMode.NATIVE_TOOL_RESULTS)
		assertThat(OllamaExecutorConfig().forProfile(profile).toolMode).isEqualTo(ToolMode.NATIVE_TOOL_RESULTS)
		assertThat(profile.recordOf(ModelProfileRecord("m:1", null, null)).toolMode).isEqualTo("NATIVE_TOOL_RESULTS")
		// The shipped profiles keep the inlined transport until Order 10 chooses (#1631).
		DispatcherModelProfiles.shipped.profiles.values.forEach { shippedProfile ->
			assertThat(shippedProfile.toolMode, name = shippedProfile.id).isEqualTo(ToolMode.INLINED_TOOL_CALLS)
		}
	}

	@Test
	fun `a profile that names an unknown tool mode does not load`() {
		assertFailure { load("p.tag=m:1\np.toolMode=SMOKE_SIGNALS\n") }.messageContains("toolMode")
	}

	@Test
	fun `a JSON-plan profile on the V2 surface loads (Issue 1632)`() {
		val profile = load("p.tag=m:1\np.toolMode=JSON_PLAN\np.promptVariant=V2\n").byId("p")

		assertThat(profile?.toolMode).isEqualTo(ToolMode.JSON_PLAN)
	}

	@Test
	fun `a JSON-plan profile on a V1 variant does not load (Issue 1632)`() {
		assertFailure { load("p.tag=m:1\np.toolMode=JSON_PLAN\np.promptVariant=REVISED\n") }
			.messageContains("JSON_PLAN")
	}

	@Test
	fun `a -D tool mode sets the run's mode after the -D prompt variant and is no override (Issues 1632 and 1631)`() {
		val profile =
			shipped.resolve(
				DEFAULT_TAG,
				flags(
					DispatcherRunConfig.PROP_PROMPT_VARIANT to "V2",
					DispatcherModelProfiles.PROP_TOOL_MODE to "JSON_PLAN"
				)
			)

		assertThat(profile.toolMode).isEqualTo(ToolMode.JSON_PLAN)
		assertThat(profile.overrides).isEqualTo(listOf("promptVariant"))
	}

	@Test
	fun `a -D tool mode alone keeps a V2 profile unoverridden so the run keeps profileMatch (Issue 1631)`() {
		val profile =
			shipped.resolve(
				DEFAULT_TAG,
				flags(
					DispatcherModelProfiles.PROP_PROFILE to "thinkingcap-qwen-dispatcher",
					DispatcherModelProfiles.PROP_TOOL_MODE to "NATIVE_TOOL_RESULTS"
				)
			)

		assertThat(profile.toolMode).isEqualTo(ToolMode.NATIVE_TOOL_RESULTS)
		assertThat(profile.overrides).isEqualTo(emptyList())
		assertThat(DispatcherModelProfiles.OVERRIDABLE_KEYS).doesNotContain("toolMode")
	}

	@Test
	fun `a -D JSON-plan tool mode on a V1 profile is ignored with the profile's mode kept (Issue 1632)`() {
		val profile = shipped.resolve(DEFAULT_TAG, flags(DispatcherModelProfiles.PROP_TOOL_MODE to "JSON_PLAN"))

		assertThat(profile.toolMode).isEqualTo(ToolMode.INLINED_TOOL_CALLS)
		assertThat(profile.overrides).isEqualTo(emptyList())
	}

	@Test
	fun `a malformed value or an unknown key does not load`() {
		assertFailure { load("p.tag=m:1\np.temperature=hot\n") }.messageContains("temperature")
		assertFailure { load("p.tag=m:1\np.temprature=0.3\n") }.messageContains("unknown profile key")
	}

	@Test
	fun `a tag with no shipped profile does not start`() {
		assertFailure { shipped.resolve(DEFAULT_TAG, flags(DispatcherRunConfig.PROP_MODEL to "llama3.1:8b")) }
			.isInstanceOf(IllegalStateException::class)
			.messageContains("'llama3.1:8b' has no shipped model profile")
	}

	@Test
	fun `the -D profile flag starts a tag with no shipped profile on the named profile`() {
		val profile =
			shipped.resolve(
				DEFAULT_TAG,
				flags(DispatcherRunConfig.PROP_MODEL to "llama3.1:8b", DispatcherModelProfiles.PROP_PROFILE to "qwen25-7b-instruct")
			)

		assertThat(profile.id).isEqualTo("qwen25-7b-instruct")
		assertThat(profile.derivedTag).isEqualTo("llama3.1:8b")
		assertThat(profile.overrides).containsExactly("model")
	}

	@Test
	fun `the -D profile flag alone selects the profile with its own tag`() {
		val profile =
			shipped.resolve(
				DEFAULT_TAG,
				flags(DispatcherModelProfiles.PROP_PROFILE to "thinkingcap-qwen-dispatcher")
			)

		assertThat(profile.derivedTag).isEqualTo(THINKING_CAP_TAG)
		assertThat(profile.overrides).isEmpty()
	}

	@Test
	fun `a -D prompt variant whose surface budget does not fit the profile's num_ctx does not start`() {
		// A V1 variant on ThinkingCap: the V1 budget of 12,400 plus num_predict 8,192 is not below num_ctx 16,384.
		assertFailure {
			shipped.resolve(
				DEFAULT_TAG,
				flags(
					DispatcherModelProfiles.PROP_PROFILE to "thinkingcap-qwen-dispatcher",
					DispatcherRunConfig.PROP_PROMPT_VARIANT to "REVISED"
				)
			)
		}.isInstanceOf(IllegalStateException::class)
			.hasMessage(
				"Profile 'thinkingcap-qwen-dispatcher': num_ctx 16384 cannot hold the V1 prompt budget of 12400 tokens " +
					"plus num_predict 8192 (Issue #1637)"
			)
	}

	@Test
	fun `a -D profile flag that names no profile does not start`() {
		assertFailure { shipped.resolve(DEFAULT_TAG, flags(DispatcherModelProfiles.PROP_PROFILE to "nope")) }
			.hasMessage(
				"interlocksim.dispatcher.profile=nope names no shipped model profile " +
					"(shipped: [qwen25-7b-instruct, thinkingcap-qwen-dispatcher])"
			)
	}

	@Test
	fun `name and name latest resolve to one profile`() {
		assertThat(shipped.byTag("thinkingcap-qwen-dispatcher")).isSameInstanceAs(shipped.byTag(THINKING_CAP_TAG))
		assertFailure { load("a.tag=m\nb.tag=m:latest\n") }.messageContains("more than one profile")
	}

	@Test
	fun `precedence is -D over the profile over the code constant`() {
		val profiles = load("p.tag=m:1\np.inferenceTimeoutSeconds=77\n")
		val fromFile = profiles.resolve("m:1", noFlags)
		val fromFlag = profiles.resolve("m:1", flags(DispatcherRunConfig.PROP_INFERENCE_TIMEOUT_SECONDS to "88"))

		assertThat(fromFile.inferenceTimeoutSeconds).isEqualTo(77L)
		assertThat(fromFile.maxActionsPerTick, name = "code tier").isEqualTo(DispatcherRunConfig.DEFAULT_MAX_ACTIONS_PER_TICK)
		assertThat(fromFlag.inferenceTimeoutSeconds).isEqualTo(88L)
		assertThat(fromFlag.overrides).containsExactly("inferenceTimeoutSeconds")
	}

	@Test
	fun `a malformed -D value keeps the profile value and is not an override`() {
		val profile = shipped.resolve(DEFAULT_TAG, flags(DispatcherRunConfig.PROP_TEMPERATURE to "warm"))

		assertThat(profile.temperature).isEqualTo(0.28f)
		assertThat(profile.overrides).isEmpty()
	}

	/** kotlin-tech-lead Phase 4 F5: a value that parses but fails the profile's range check is named as such. */
	@Test
	fun `an out-of-range -D value keeps the profile value and is logged as out of range, not unparseable`() {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val packageLogger = LoggerFactory.getLogger(DispatcherModelProfiles::class.java.packageName) as LogbackLogger
		packageLogger.addAppender(appender)
		val profile =
			try {
				shipped.resolve(DEFAULT_TAG, flags(DispatcherRunConfig.PROP_TEMPERATURE to "1.5"))
			} finally {
				packageLogger.detachAppender(appender)
			}

		assertThat(profile.temperature).isEqualTo(0.28f)
		assertThat(profile.overrides).isEmpty()
		val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
		assertThat(warning).contains("out of range")
		assertThat(warning).contains("temperature must be in [0, 1]")
		assertThat(warning.contains("unparseable"), name = "worded as unparseable: $warning").isFalse()
	}

	@Test
	fun `every overridable -D key reaches the profile and is listed sorted`() {
		val profile =
			shipped.resolve(
				DEFAULT_TAG,
				flags(
					DispatcherRunConfig.PROP_TEMPERATURE to "0.5",
					DispatcherRunConfig.PROP_PROMPT_VARIANT to "BASELINE",
					DispatcherRunConfig.PROP_INFERENCE_TIMEOUT_SECONDS to "40",
					DispatcherRunConfig.PROP_MAX_ACTIONS_PER_TICK to "2",
					DispatcherRunConfig.PROP_CIRCUIT_BREAKER_FAILURE_THRESHOLD to "4",
					DispatcherRunConfig.PROP_CIRCUIT_BREAKER_COOLDOWN_SECONDS to "70",
					DispatcherRunConfig.PROP_IDLE_BOUND_SIM_SECONDS to "400",
					DispatcherModelProfiles.PROP_WARNING_LEAD_TIME to "30",
					DispatcherModelProfiles.PROP_TOOL_MODE to "NATIVE_TOOL_RESULTS"
				)
			)

		assertThat(profile.temperature).isEqualTo(0.5f)
		assertThat(profile.toolMode).isEqualTo(ToolMode.NATIVE_TOOL_RESULTS)
		assertThat(profile.promptVariant).isEqualTo(PromptVariant.BASELINE)
		assertThat(profile.inferenceTimeoutSeconds).isEqualTo(40L)
		assertThat(profile.maxActionsPerTick).isEqualTo(2)
		assertThat(profile.circuitBreakerFailureThreshold).isEqualTo(4)
		assertThat(profile.circuitBreakerCooldownSeconds).isEqualTo(70.0)
		assertThat(profile.idleBoundSimSeconds).isEqualTo(400.0)
		assertThat(profile.warningLeadTimeSimSeconds).isEqualTo(30.0)
		assertThat(profile.overrides).isEqualTo(DispatcherModelProfiles.OVERRIDABLE_KEYS.sorted())
	}

	@Test
	fun `a profile whose every value differs reaches the executor config`() {
		val profile = differentProfile()
		val config = OllamaExecutorConfig().forProfile(profile)

		assertThat(config.modelName).isEqualTo(profile.derivedTag)
		assertThat(config.temperature).isEqualTo(profile.temperature)
		assertThat(config.contextWindowTokens).isEqualTo(profile.numCtx)
		assertThat(config.think).isEqualTo(profile.think)
		assertThat(config.maxAgentIterations).isEqualTo(profile.maxAgentIterations)
		assertThat(config.inferenceTimeout).isEqualTo(Duration.ofSeconds(profile.inferenceTimeoutSeconds))
	}

	@Test
	fun `the measured part matches when the hash and num_predict equal the declared ones`() {
		val profile = differentProfile()
		val measured = ModelProfileRecord(profile.derivedTag, modelfileSha256 = "abc", numPredict = 1000)

		assertThat(profile.matches(measured)).isEqualTo(true)
		assertThat(profile.matches(measured.copy(numPredict = 999))).isEqualTo(false)
		assertThat(profile.matches(measured.copy(modelfileSha256 = "def"))).isEqualTo(false)
		assertThat(profile.matches(measured.copy(modelfileSha256 = null)), name = "not measured").isNull()
		assertThat(profile.copy(expectedModelfileSha256 = null).matches(measured.copy(modelfileSha256 = "x")))
			.isEqualTo(true)
	}

	@Test
	fun `the run record holds the declared values that RunParameters does not`() {
		val profile = differentProfile().copy(overrides = listOf("temperature"), minimumPacedSpeed = 0.25)
		val record = profile.recordOf(ModelProfileRecord(profile.derivedTag, "abc", 1000))

		assertThat(record)
			.isEqualTo(
				ModelProfileRecord(
					tag = profile.derivedTag,
					modelfileSha256 = "abc",
					numPredict = 1000,
					profileId = "other",
					think = false,
					numCtx = 8192L,
					toolMode = "INLINED_TOOL_CALLS",
					maxAgentIterations = 9,
					expectedP95CycleLatencySeconds = 12.0,
					idleBoundSimSeconds = 222.0,
					warningLeadTimeSimSeconds = 33.0,
					// Issue #1636: an overridden profile is not the profile as declared, whatever Ollama reports.
					profileMatch = false,
					profileOverrides = listOf("temperature"),
					minimumPacedSpeed = 0.25
				)
			)
	}

	@Test
	fun `a run without overrides matches when the measured part does`() {
		val profile = differentProfile()

		assertThat(profile.recordOf(ModelProfileRecord(profile.derivedTag, "abc", 1000)).profileMatch).isEqualTo(true)
	}

	@Test
	fun `a -D value equal to the profile's own value is no override and the record matches`() {
		// TSE ruling F3 (#1630 findings): a sweep cell sends a-3 on every run; the default profile's value is 3.
		val profile = shipped.resolve(DEFAULT_TAG, flags(DispatcherRunConfig.PROP_MAX_ACTIONS_PER_TICK to "3"))

		assertThat(profile.maxActionsPerTick).isEqualTo(3)
		assertThat(profile.overrides).isEmpty()
		val measured = ModelProfileRecord(profile.derivedTag, "abc", profile.expectedNumPredict)
		assertThat(profile.recordOf(measured).profileMatch).isEqualTo(true)
	}

	@Test
	fun `a -D value that differs from the profile's value stays an override`() {
		val profile = shipped.resolve(DEFAULT_TAG, flags(DispatcherRunConfig.PROP_MAX_ACTIONS_PER_TICK to "2"))

		assertThat(profile.overrides).containsExactly("maxActionsPerTick")
		assertThat(profile.recordOf(ModelProfileRecord(profile.derivedTag, "abc", 1000)).profileMatch).isEqualTo(false)
	}

	@Test
	fun `an override makes the record not match even when the read did not measure`() {
		val profile = differentProfile().copy(overrides = listOf("promptVariant"))

		assertThat(profile.recordOf(ModelProfileRecord(profile.derivedTag, null, null)).profileMatch).isEqualTo(false)
	}

	companion object {
		const val DEFAULT_TAG = "qwen2.5:7b-instruct"
		const val THINKING_CAP_TAG = "thinkingcap-qwen-dispatcher:latest"

		/** A profile in which every value differs from the default profile's. */
		fun differentProfile(): DispatcherModelProfile =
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
	}
}
