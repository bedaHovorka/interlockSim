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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

/**
 * Unit tests for [DispatcherDefaultsResource] (Issue #834, SP2c.11).
 *
 * These tests construct in-memory streams rather than touching the real classpath resource, so
 * they can exercise "absent" and "malformed" failure modes that the shipped file (by construction)
 * never exhibits. The one exception is the last test, which is the regression lock for #834's
 * "no default's value changes" requirement: it reads the real shipped resource.
 */
@DisplayName("SP2c.11 — DispatcherDefaultsResource: committed-file tier loader (#834)")
class DispatcherDefaultsResourceTest {
	private fun streamOf(text: String) = ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8))

	@Test
	@DisplayName("absent resource (null stream) falls back to no values, no exception")
	fun absentStreamYieldsNoValues() {
		val resource = DispatcherDefaultsResource.fromStream(null)

		for (key in DispatcherDefaultsResource.RECOGNIZED_KEYS) {
			assertThat(resource.lookup(key)).isNull()
		}
	}

	@Test
	@DisplayName("malformed properties syntax falls back to no values, no exception")
	fun malformedStreamYieldsNoValues() {
		// An invalid \u escape makes java.util.Properties#load throw IllegalArgumentException
		// (not IOException, despite the method's checked-exception signature only mentioning the
		// latter) — see DispatcherDefaultsResource.fromStream's matching catch clause.
		val resource = DispatcherDefaultsResource.fromStream(streamOf("interlocksim.dispatcher.historyN=\\uZZZZ"))

		assertThat(resource.lookup(DispatcherRunConfig.PROP_HISTORY_N)).isNull()
	}

	@Test
	@DisplayName("#1633: the WARN of an absent or malformed file says the default model profile cannot be resolved")
	fun failureWarnNamesTheUnresolvableDefaultProfile() {
		val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		rootLogger.addAppender(appender)
		try {
			DispatcherDefaultsResource.fromStream(null)
			DispatcherDefaultsResource.fromStream(streamOf("interlocksim.dispatcher.historyN=\\uZZZZ"))
		} finally {
			rootLogger.detachAppender(appender)
		}

		val warns = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
		assertThat(warns).hasSize(2)
		for (warn in warns) {
			assertThat(warn).contains("the default model profile cannot be resolved")
			assertThat(warn).doesNotContain("every dispatcher setting")
		}
	}

	@Test
	@DisplayName("a recognized key is exposed via lookup")
	fun recognizedKeyIsExposed() {
		val resource = DispatcherDefaultsResource.fromStream(streamOf("interlocksim.dispatcher.historyN=7"))

		assertThat(resource.lookup(DispatcherRunConfig.PROP_HISTORY_N)).isEqualTo("7")
	}

	@Test
	@DisplayName("an unknown key is ignored, not exposed, and does not break parsing of known keys")
	fun unknownKeyIsIgnored() {
		val resource =
			DispatcherDefaultsResource.fromStream(
				streamOf(
					"""
					interlocksim.dispatcher.historyN=7
					interlocksim.dispatcher.historyNTypo=99
					""".trimIndent()
				)
			)

		assertThat(resource.lookup(DispatcherRunConfig.PROP_HISTORY_N)).isEqualTo("7")
		assertThat(resource.lookup("interlocksim.dispatcher.historyNTypo")).isNull()
	}

	@Test
	@DisplayName("the shipped resource yields exactly the values #834's sweep chose (#834 regression lock)")
	fun shippedResourceMatchesChosenDefaults() {
		// The lock's PURPOSE is unchanged: no value in the shipped file may drift without a
		// deliberate edit here. Only its expectations moved, once, when #834's sweep decided two
		// of them (#834; the evidence for every value is restated in
		// docs/GOAL_10_SP2C14_RELIABILITY_REPORT.md §12.1).
		//
		// historyN 3 -> 0 is therefore asserted against the SWEEP's value, not against the compiled
		// constant it no longer equals. Issue #1587 moved the model-dependent keys (the sweep's
		// promptVariant=REVISED among them) to dispatcher-model-profiles.properties: here they are
		// unrecognized, and DispatcherModelProfilesTest pins them one by one in the default profile.
		val shipped = DispatcherDefaultsResource.shipped

		assertThat(shipped.lookup(DispatcherRunConfig.PROP_TICK_PERIOD_MS)).isEqualTo("0")
		// Sweep: c7Clean 8/10 at historyN=0 in all four cells, 0/10 at historyN=3 in all four.
		assertThat(shipped.lookup(DispatcherRunConfig.PROP_HISTORY_N)).isEqualTo("0")
		// The default profile id names the default model (Issues #1587, #1633): no model tag in this file, none in code.
		assertThat(shipped.lookup(DispatcherModelProfiles.PROP_DEFAULT_PROFILE)).isEqualTo("qwen25-7b-instruct")
		assertThat(shipped.lookup(DispatcherRunConfig.PROP_MODEL)).isNull()
		assertThat(DispatcherDefaultsResource.RECOGNIZED_KEYS.contains(DispatcherRunConfig.PROP_MODEL)).isEqualTo(false)
		// Issue #1587: the model-dependent keys are values of the profile, not of this file.
		listOf(
			DispatcherRunConfig.PROP_MAX_ACTIONS_PER_TICK,
			DispatcherRunConfig.PROP_INFERENCE_TIMEOUT_SECONDS,
			DispatcherRunConfig.PROP_TEMPERATURE,
			DispatcherRunConfig.PROP_PROMPT_VARIANT,
			DispatcherRunConfig.PROP_CIRCUIT_BREAKER_FAILURE_THRESHOLD,
			DispatcherRunConfig.PROP_CIRCUIT_BREAKER_COOLDOWN_SECONDS,
			DispatcherRunConfig.PROP_IDLE_BOUND_SIM_SECONDS
		).forEach { key ->
			assertThat(shipped.lookup(key), name = key).isNull()
			assertThat(DispatcherDefaultsResource.RECOGNIZED_KEYS.contains(key), name = key).isEqualTo(false)
			assertThat(
				DispatcherModelProfiles.OVERRIDABLE_KEYS.contains(key.removePrefix(DispatcherRunConfig.PREFIX)),
				name = key
			).isEqualTo(true)
		}
		// Issue #1485 (ruling R1 and R4): the engine-liveness trigger's committed values.
		assertThat(shipped.lookup(DispatcherRunConfig.PROP_WATCHDOG_ENGINE_LIVENESS)).isEqualTo("true")
		assertThat(shipped.lookup(DispatcherRunConfig.PROP_WATCHDOG_MARGIN)).isEqualTo("1.5")
		assertThat(shipped.lookup(DispatcherRunConfig.PROP_WATCHDOG_FLOOR_SECONDS)).isEqualTo("120")
		assertThat(shipped.lookup(DispatcherRunConfig.PROP_WATCHDOG_FLOOR_SECONDS_PER_SIM_SECOND)).isEqualTo("0.05")
		assertThat(shipped.lookup(DispatcherRunConfig.PROP_WATCHDOG_GRACE_SECONDS)).isEqualTo("10")
	}
}
