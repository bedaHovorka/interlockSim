/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Issue #1413: the LLM runtime has no rule fallback, by construction. Owner rulings R6 and R7 of Goal 9B: in an LLM
 * run no fallback acts after a silent cycle. The planner of the LLM arm ([KoogAgentPlanAdapter]), the driver that runs
 * it ([cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver]) and its measuring decorator ([MeasuringPlanAdapter]) must
 * not hold a [Dispatcher] (the type `RuleBasedDispatcher` implements) and must not name the rule-based dispatcher
 * or the removed fallback members in code, nor `ExpiredRouteQuarantine` (the test-source reference consumer of
 * expired routes, Issue #1616: the SP6 wired proof). Comments and string prose may tell the history.
 *
 * The rule-based arms keep their dispatcher; they are wired elsewhere (`ExampleRegistry`, `:fast-sim`).
 */
class LlmRuntimeHasNoRuleFallbackArchitectureTest {
	private val runtimeFiles =
		listOf(
			"src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/planner/KoogAgentPlanAdapter.kt",
			"src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/planner/MeasuringPlanAdapter.kt",
			"src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/AgentLoopDriver.kt"
		)

	/** The names that may not occur in the code of the LLM runtime. */
	private val forbidden =
		listOf(
			Regex("""\bRuleBasedDispatcher\b"""),
			Regex("""\bRuleBasedPlanAdapter\b"""),
			Regex("""\bfallbackDispatcher\b"""),
			Regex("""\brunFallback\b"""),
			// Issue #1616 (SP6 wired proof): nor the test-source reference consumer of expired routes.
			Regex("""\bExpiredRouteQuarantine\b""")
		)

	/**
	 * The two widened rules, matched on [withoutStringContents]-stripped lines so they hunt identifiers, not prose: a
	 * fully-qualified `sim.Dispatcher` reference and any bare word `fallback` are reintroductions, while a log label
	 * carrying the word ([MeasuringPlanAdapter]'s `fallback=` summary figures) stays legal. Comments are already
	 * exempt ([codeLines]); string contents join them.
	 */
	private val forbiddenInCodeOnly =
		listOf(
			Regex("""\bsim\.(RuleBased)?Dispatcher\b"""),
			Regex("""\bfallback\b""")
		)

	/** One ordinary string literal, for [withoutStringContents]; the three scanned files use no text blocks. */
	private val stringLiteral = Regex("\"(?:\\\\.|[^\"\\\\])*\"")

	/** [line] with the contents of its ordinary string literals blanked, so widened prose stops reading as code. */
	private fun withoutStringContents(line: String): String = line.replace(stringLiteral, "\"\"")

	/** The lines of [file] without KDoc, block comments and line comments: comments may tell the history. */
	private fun codeLines(file: Path): List<String> =
		Files
			.readAllLines(file)
			.map { it.trim() }
			.filterNot { it.startsWith("*") || it.startsWith("/*") || it.startsWith("//") }
			.map { it.substringBefore("//").trim() }

	@Test
	fun `the code of the LLM runtime names neither the rule-based dispatcher nor the fallback`() {
		val hits =
			runtimeFiles
				.flatMap { name ->
					val file = Path.of(name)
					check(Files.isRegularFile(file)) { "missing runtime file $name (renamed? update this test)" }
					val lines = codeLines(file)
					val identifierHits =
						lines.flatMap { line ->
							forbidden.filter { it.containsMatchIn(line) }.map { "${file.fileName}: $line" }
						}
					val codeOnlyHits =
						lines.flatMap { line ->
							forbiddenInCodeOnly
								.filter { it.containsMatchIn(withoutStringContents(line)) }
								.map { "${file.fileName}: $line" }
						}
					identifierHits + codeOnlyHits
				}

		assertThat(hits, "references to the rule fallback in the LLM runtime (Issue #1413)").isEmpty()
	}

	@Test
	fun `the LLM planner holds no Dispatcher and has no fallback member`() {
		val type = KoogAgentPlanAdapter::class.java
		val dispatcherParameters =
			type.declaredConstructors.flatMap { constructor ->
				constructor.parameterTypes.filter { Dispatcher::class.java.isAssignableFrom(it) }.map { it.name }
			}
		val dispatcherFields =
			type.declaredFields.filter { Dispatcher::class.java.isAssignableFrom(it.type) }.map { it.name }
		val fallbackMembers =
			(type.declaredMethods.map { it.name } + type.declaredFields.map { it.name })
				.filter { it.contains("fallback", ignoreCase = true) || it.contains("latestObservation") }

		assertThat(dispatcherParameters, "Dispatcher constructor parameters").isEmpty()
		assertThat(dispatcherFields, "Dispatcher fields").isEmpty()
		assertThat(fallbackMembers, "fallback members").isEmpty()
	}
}
