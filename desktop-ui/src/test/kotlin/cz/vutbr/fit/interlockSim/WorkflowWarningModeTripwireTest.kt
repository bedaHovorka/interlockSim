/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Every Gradle call of the CI workflows prints all deprecation warnings (Issue #1872).
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThanOrEqualTo
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Tripwire (Issue #1872): `gradle.properties` sets `org.gradle.warning.mode=summary` for local runs, so each
 * `./gradlew` call of the CI workflows must carry `--warning-mode=all`. A forgotten flag shrinks the
 * record of the deprecation warnings, and nothing else shows it.
 *
 * The Docker build context has no `.github/`, so the scan is skipped there and nowhere else: every checkout, CI
 * included, has the workflows. The scan is not vacuous: it fails when it finds fewer than [MIN_CALLS] calls.
 *
 * Boundary: a comment line inside a `\` continuation is dropped before the join, so a call that spans the
 * comment reads its flag although the shell would run the call without it. No workflow of this repository
 * nests a comment inside a continuation; write the comment above or after the whole call.
 */
class WorkflowWarningModeTripwireTest {
	@Test
	fun `every Gradle call of the workflows carries the warning mode flag`() {
		val workflows = File("../.github/workflows")
		assumeTrue(workflows.parentFile.isDirectory, ".github/ is not in the Docker build context")

		val calls =
			workflows
				.listFiles { file -> file.extension == "yml" || file.extension == "yaml" }
				.orEmpty()
				.sortedBy { it.name }
				.flatMap { file -> gradleCallsOf(file.readText()).map { "${file.name}: $it" } }

		assertThat(calls.size).isGreaterThanOrEqualTo(MIN_CALLS)
		assertThat(calls.filterNot { FLAG in it }).isEmpty()
	}

	@Test
	fun `a call without the flag is found in each spelling of a run block`() {
		val yaml =
			"""
			|# ./gradlew inAComment
			|run: chmod +x gradlew
			|run: ./gradlew plain
			|run: |
			|  ./gradlew continued \
			|    --warning-mode=all
			|  ./gradlew first && ./gradlew second --warning-mode=all
			|  # ./gradlew alsoAComment
			|  ./gradlew background & ./gradlew flagInAComment # --warning-mode=all
			|run: >-
			|  xvfb-run -a
			|  ./gradlew folded
			|  --warning-mode=all
			|run: >
			|  ./gradlew foldedPlain
			|  --warning-mode=all
			|  echo '--warning-mode=all' && ./gradlew quoted
			|env:
			|  A: b
			""".trimMargin()

		assertThat(gradleCallsOf(yaml).filterNot { FLAG in it })
			.containsExactly(
				"./gradlew plain",
				"./gradlew first",
				"./gradlew background",
				"./gradlew flagInAComment",
				"./gradlew quoted"
			)
	}

	/** The `./gradlew` calls of a workflow file, each on one line: comments dropped, `\` and `>-` lines joined. */
	private fun gradleCallsOf(yaml: String): List<String> {
		val lines = yaml.lines().filterNot { it.trimStart().startsWith("#") }
		val joined = mutableListOf<String>()
		var foldedIndent: Int? = null
		for (line in lines) {
			val indent = line.length - line.trimStart().length
			if (foldedIndent != null && line.isNotBlank() && indent <= foldedIndent) foldedIndent = null
			val continues = joined.isNotEmpty() && (foldedIndent != null || joined.last().endsWith("\\"))
			if (continues) {
				joined[joined.lastIndex] = joined.last().removeSuffix("\\").trimEnd() + " " + line.trim()
			} else {
				joined += line.trimEnd()
			}
			if (FOLDED_BLOCK.containsMatchIn(line)) foldedIndent = indent
		}
		return joined.flatMap { line ->
			line
				.substringBefore(" #")
				.split("&", "|", ";")
				.filter { CALL in it }
				.map { CALL + it.substringAfter(CALL).trimEnd() }
		}
	}

	private companion object {
		const val CALL = "./gradlew"
		const val FLAG = "--warning-mode=all"

		/** Below the calls of today (15 on 2026-12-31), but no scan of a wrong folder reaches it. */
		const val MIN_CALLS = 10

		val FOLDED_BLOCK = Regex("""run:\s*>[-+]?\s*$""")
	}
}
