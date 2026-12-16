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
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * A source-scan tripwire (in the manner of `:core:dtMaxSingleSiteCheck`) for Issue #1633 (SP11.10, "never
 * hard-coded"): no model-dependent value of the dispatcher is a code constant of `:dispatcher-agent`.
 *
 * - No code line of `src/main/kotlin` names a model tag in a string literal: a new model needs a profile in
 *   `dispatcher-model-profiles.properties`, never a code change. KDoc and comments may name the models they were
 *   measured on.
 * - The removed constants (`DEFAULT_MODEL_NAME`, `MAX_ROUTE_SECTION_TOKENS`, `DEFAULT_CONTEXT_WINDOW_TOKENS`,
 *   `KoogAgentPlanAdapter.DEFAULT_TIMEOUT_SECONDS`) and the model-name deny-set of `validateToolCapableModel` stay
 *   gone. The profile loader (`DispatcherModelProfiles`) keeps its code tier for a key a profile leaves out.
 * - `PromptTokenEstimate` is the uncalibrated fallback: the prompt budget measures through `PromptBudget.tokensOf`
 *   (the profile's calibration factor of #1637), so the estimate is read only by `PromptBudget` and by the ADR's
 *   fixed tool-result caps (`CommandOutcomeText`).
 */
class ModelConstantsTripwireTest {
	private val sources: List<Path> =
		Files.walk(Path.of("src/main/kotlin")).use { walk ->
			walk.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }.toList()
		}

	/** The code lines of [file]: lines of a KDoc or block comment and `//` comments are left out. */
	private fun codeLines(file: Path): List<Pair<Int, String>> {
		var inComment = false
		return Files.readAllLines(file).mapIndexedNotNull { index, raw ->
			val line = raw.trim()
			val code =
				when {
					inComment -> {
						if (line.contains("*/")) inComment = false
						null
					}
					line.startsWith("/*") -> {
						inComment = !line.contains("*/")
						null
					}
					line.startsWith("//") || line.startsWith("*") -> null
					else -> line.substringBefore(" //")
				}
			code?.let { (index + 1) to it }
		}
	}

	private fun hits(
		pattern: Regex,
		allowedFiles: Set<String> = emptySet()
	): List<String> =
		sources
			.filterNot { it.fileName.toString() in allowedFiles }
			.flatMap { file ->
				codeLines(file).filter { (_, code) -> pattern.containsMatchIn(code) }.map { (n, code) ->
					"${file.fileName}:$n: $code"
				}
			}

	@Test
	fun `the scan sees the module's sources`() {
		assertThat(sources, name = "src/main/kotlin of :dispatcher-agent").isNotEmpty()
	}

	@Test
	fun `no production code line names a model tag`() {
		val modelTag = Regex("""(?i)"[^"]*\b(qwen|llama|mistral|gemma|phi\d|deepseek|thinkingcap)[^"]*"""")
		assertThat(
			hits(modelTag, allowedFiles = PROFILE_LOADER),
			name = "model tags in code (put them in a model profile, Issue #1633)"
		).isEmpty()
	}

	@Test
	fun `the removed model constants stay removed`() {
		val removed =
			Regex(
				"""\b(DEFAULT_MODEL_NAME|MAX_ROUTE_SECTION_TOKENS|DEFAULT_CONTEXT_WINDOW_TOKENS|""" +
					"""DEFAULT_TIMEOUT_SECONDS|validateToolCapableModel)\b"""
			)
		assertThat(hits(removed, allowedFiles = PROFILE_LOADER), name = "removed model constants (Issue #1633)").isEmpty()
	}

	@Test
	fun `the prompt budget measures through the calibrated count, the raw estimate only in its fallback owners`() {
		val rawEstimate = Regex("""\bPromptTokenEstimate\.of\(""")
		assertThat(
			hits(rawEstimate, allowedFiles = setOf("PromptBudget.kt", "CommandOutcomeText.kt")),
			name = "raw PromptTokenEstimate reads outside PromptBudget (Issue #1633)"
		).isEmpty()
	}

	private companion object {
		/** The profile loader and its value class: their code tier fills a key a profile leaves out. */
		val PROFILE_LOADER = setOf("DispatcherModelProfiles.kt", "DispatcherModelProfile.kt")
	}
}
