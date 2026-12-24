/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.io.File
import java.security.MessageDigest

/**
 * The live stages of the model acceptance test (Issue #1631; manual, live Ollama, never in CI), one `ollama-test`
 * JUnit class per stage, run in [Order] by the manual Gradle task `:dispatcher-agent:modelAcceptance`, which alone
 * sets [PROP_RUN_FILE]: a plain `integrationTest` with Ollama reachable never starts them. The guard is on each stage
 * class, since JUnit's `@EnabledIfSystemProperty` is not inherited. Each stage resumes from
 * what the earlier runs left in [PROP_OUT] (`build/acceptance/`), so re-invoking the task continues the run.
 *
 * ```
 * ./gradlew :dispatcher-agent:modelAcceptance -PacceptanceRun=<run file>
 * ```
 */
@Tag("ollama-test")
abstract class AcceptanceLive : DispatcherKoinTestBase() {
	protected fun harness(): ModelAcceptanceHarness {
		val runFile = File(checkNotNull(System.getProperty(PROP_RUN_FILE)))
		val jar = File(checkNotNull(System.getProperty(PROP_JAR)) { "$PROP_JAR names no jar" })
		val out = File(checkNotNull(System.getProperty(PROP_OUT)) { "$PROP_OUT names no folder" })
		val endpoint = System.getenv("OLLAMA_BASE_URL")?.takeIf { it.isNotBlank() } ?: DEFAULT_OLLAMA
		out.mkdirs()
		return ModelAcceptanceHarness(
			run = AcceptanceRunFile.parse(runFile.readText()),
			outRoot = out,
			endpoint = endpoint,
			provenance = Provenance(System.getProperty(PROP_COMMIT) ?: "unknown", sha256(jar)),
			wiredRunner = JarWiredRunner(jar, out.resolve("aiSweep.log"))
		)
	}

	companion object {
		const val PROP_RUN_FILE: String = "interlocksim.acceptance.runFile"
		const val PROP_OUT: String = "interlocksim.acceptance.out"
		const val PROP_JAR: String = "interlocksim.acceptance.jar"
		const val PROP_COMMIT: String = "interlocksim.acceptance.commit"
		private const val DEFAULT_OLLAMA = "http://localhost:11434"

		fun sha256(file: File): String =
			if (!file.exists()) {
				"missing: $file"
			} else {
				MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
			}
	}
}

/** Item 1: the preflight of every profile; a failed line stops every later stage. */
@Order(1)
@EnabledIfSystemProperty(named = AcceptanceLive.PROP_RUN_FILE, matches = ".+")
class AcceptancePreflightLiveCheck : AcceptanceLive() {
	@Test
	fun `item 1 - preflight`() {
		harness().use { it.preflight() }
	}
}

/** Item 2: L1 on the recorded cycle messages of both corpora. */
@Order(2)
@EnabledIfSystemProperty(named = AcceptanceLive.PROP_RUN_FILE, matches = ".+")
class AcceptanceL1LiveCheck : AcceptanceLive() {
	@Test
	fun `item 2 - L1 legal calls`() {
		harness().use { it.trials(TrialItem.L1) }
	}
}

/** Item 3: L2 after an injected typed denial. */
@Order(3)
@EnabledIfSystemProperty(named = AcceptanceLive.PROP_RUN_FILE, matches = ".+")
class AcceptanceL2LiveCheck : AcceptanceLive() {
	@Test
	fun `item 3 - L2 correction after a typed denial`() {
		harness().use { it.trials(TrialItem.L2) }
	}
}

/** Item 4: L3, valid calls that take the asked action, then a text end. */
@Order(4)
@EnabledIfSystemProperty(named = AcceptanceLive.PROP_RUN_FILE, matches = ".+")
class AcceptanceL3LiveCheck : AcceptanceLive() {
	@Test
	fun `item 4 - L3 valid calls then text`() {
		harness().use { it.trials(TrialItem.L3) }
	}
}

/** Items 6 and 7: the lock-stepped run of each cell. */
@Order(5)
@EnabledIfSystemProperty(named = AcceptanceLive.PROP_RUN_FILE, matches = ".+")
class AcceptancePerfLiveCheck : AcceptanceLive() {
	@Test
	fun `items 6 and 7 - context and figures`() {
		harness().use { it.perf() }
	}
}

/** Item 8: the wired `aiSweep` runs. */
@Order(6)
@EnabledIfSystemProperty(named = AcceptanceLive.PROP_RUN_FILE, matches = ".+")
class AcceptanceWiredLiveCheck : AcceptanceLive() {
	@Test
	fun `item 8 - wired runs`() {
		harness().use { it.wired() }
	}
}

/** The result file of each model, written from whatever the stages left (a failed stage included). */
@Order(7)
@EnabledIfSystemProperty(named = AcceptanceLive.PROP_RUN_FILE, matches = ".+")
class AcceptanceResultLiveCheck : AcceptanceLive() {
	@Test
	fun `result file`() {
		harness().use { harness -> harness.writeResults().forEach { println(it.markdown()) } }
	}
}
