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
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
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
 *   `dispatcher-model-profiles.properties`, never a code change. Two patterns: the known model families anywhere in
 *   a literal, and the family-independent Ollama tag shape (`name:tag`) as a whole literal, so an unfamiliar model is
 *   caught too. KDoc and comments may name the models they were measured on. The scan is per line: a tag inside a
 *   multi-line raw string (`"""` across lines) is not seen.
 * - The removed constants (`DEFAULT_MODEL_NAME`, `MAX_ROUTE_SECTION_TOKENS`, `DEFAULT_CONTEXT_WINDOW_TOKENS`,
 *   `KoogAgentPlanAdapter.DEFAULT_TIMEOUT_SECONDS`) and the model-name deny-set of `validateToolCapableModel` stay
 *   gone. The profile loader's code tier (for a key a profile leaves out) names no tag; only the family pattern
 *   exempts one file, whose calibration-source string names a tokenizer family in prose.
 * - `PromptTokenEstimate` is the uncalibrated fallback: the prompt budget measures through `PromptBudget.tokensOf`
 *   (the profile's calibration factor of #1637), so the estimate is read only by `PromptBudget` and by the ADR's
 *   fixed tool-result caps (`CommandOutcomeText`).
 */
class ModelConstantsTripwireTest {
	private val sources: List<Pair<String, String>> =
		Files.walk(Path.of("src/main/kotlin")).use { walk ->
			walk
				.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
				.toList()
				.map { it.fileName.toString() to Files.readString(it) }
		}

	@Test
	fun `the scan sees the module's sources`() {
		assertThat(sources, name = "src/main/kotlin of :dispatcher-agent").isNotEmpty()
	}

	@Test
	fun `no production code line names a model tag`() {
		assertThat(
			hits(sources, MODEL_FAMILY, allowedFiles = FAMILY_PROSE) + hits(sources, TAG_SHAPE),
			name = "model tags in code (put them in a model profile, Issue #1633)"
		).isEmpty()
	}

	@Test
	fun `the scanner sees an unfamiliar tag in a code line`() {
		assertThat(hits(listOf("A.kt" to "val model = \"acme-chat:3b-q4\""), TAG_SHAPE))
			.containsExactly("A.kt:1: val model = \"acme-chat:3b-q4\"")
		assertThat(hits(listOf("A.kt" to "call(\"vendor/acme:latest\")"), TAG_SHAPE)).hasSize(1)
	}

	@Test
	fun `the scanner leaves out a tag in a KDoc, a block comment or a line comment`() {
		val text =
			listOf(
				"/**",
				" * Measured on \"acme-chat:3b-q4\".",
				" */",
				"/* \"acme-chat:3b-q4\" */",
				"// \"acme-chat:3b-q4\"",
				"val x = 1 // \"acme-chat:3b-q4\""
			).joinToString("\n")

		assertThat(hits(listOf("A.kt" to text), TAG_SHAPE) + hits(listOf("A.kt" to text), MODEL_FAMILY)).isEmpty()
	}

	@Test
	fun `the scanner leaves out a template tag and a URL`() {
		val text =
			listOf(
				"val tag = \"\$x:latest\"",
				"val url = \"http://localhost:11434\"",
				"val message = \"Cell \$id: profile\""
			).joinToString("\n")

		assertThat(hits(listOf("A.kt" to text), TAG_SHAPE)).isEmpty()
	}

	@Test
	fun `the removed model constants stay removed`() {
		val removed =
			Regex(
				"""\b(DEFAULT_MODEL_NAME|MAX_ROUTE_SECTION_TOKENS|DEFAULT_CONTEXT_WINDOW_TOKENS|""" +
					"""DEFAULT_TIMEOUT_SECONDS|validateToolCapableModel)\b"""
			)
		assertThat(hits(sources, removed), name = "removed model constants (Issue #1633)").isEmpty()
	}

	@Test
	fun `the prompt budget measures through the calibrated count, the raw estimate only in its fallback owners`() {
		val rawEstimate = Regex("""\bPromptTokenEstimate\.of\(""")
		assertThat(
			hits(sources, rawEstimate, allowedFiles = setOf("PromptBudget.kt", "CommandOutcomeText.kt")),
			name = "raw PromptTokenEstimate reads outside PromptBudget (Issue #1633)"
		).isEmpty()
	}

	private companion object {
		/** A known model family anywhere in a string literal, case ignored. */
		val MODEL_FAMILY = Regex("""(?i)"[^"]*\b(qwen|llama|mistral|gemma|phi\d|deepseek|thinkingcap)[^"]*"""")

		/**
		 * Exempt from [MODEL_FAMILY] only: `DispatcherModelProfile`'s default calibration source is an English
		 * provenance string that names a tokenizer family ("... on the Qwen2.5 tokenizer ..."), not a tag. [TAG_SHAPE]
		 * scans every file; `DispatcherModelProfiles` (the loader) has no hit at all.
		 */
		val FAMILY_PROSE = setOf("DispatcherModelProfile.kt")

		/**
		 * The family-independent Ollama tag shape (`name:tag`, a namespace with `/` allowed) as a whole string literal.
		 * A template (`"${'$'}x:latest"`) and a URL (`"http://..."`, the part after `:` starts with `/`) do not match.
		 */
		val TAG_SHAPE = Regex(""""[a-z0-9][a-z0-9._/-]*:[a-z0-9][a-z0-9._-]*"""")

		/**
		 * The code lines of [text], numbered from 1: lines of a KDoc or block comment and `//` comments are left out.
		 * Per line, so a multi-line raw string is scanned line by line and a literal split across lines is not seen.
		 */
		fun codeLines(text: String): List<Pair<Int, String>> {
			var inComment = false
			return text.lines().mapIndexedNotNull { index, raw ->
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

						line.startsWith("//") || line.startsWith("*") -> {
							null
						}

						else -> {
							line.substringBefore(" //")
						}
					}
				code?.let { (index + 1) to it }
			}
		}

		/** `name:line: code` of each code line of [sources] (`(file name, text)`) that [pattern] matches. */
		fun hits(
			sources: List<Pair<String, String>>,
			pattern: Regex,
			allowedFiles: Set<String> = emptySet()
		): List<String> =
			sources
				.filterNot { (name, _) -> name in allowedFiles }
				.flatMap { (name, text) ->
					codeLines(text).filter { (_, code) -> pattern.containsMatchIn(code) }.map { (n, code) ->
						"$name:$n: $code"
					}
				}
	}
}
