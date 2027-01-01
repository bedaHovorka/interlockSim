/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Tripwire (Issue #1935): every test method of `:desktop-ui` has a default timeout against a hang. JUnit ignores an
 * unknown property name without an error, so a dropped build wiring would leave the tests without a guard; this test
 * fails instead. The property line lives in `desktop-ui/build.gradle.kts`.
 *
 * It also keeps the short timeouts out: a `@Timeout` of 15 s or less fails on a loaded machine although nothing is
 * broken. The scan reads the test sources of the module (the working directory of the test task) and skips comment
 * lines, so a KDoc example is allowed. It sees only a number literal: a short limit must not hide in a named
 * constant (today the scan's named-constant survivors carry 120 s and 150 s, both well above the wait guards), and
 * an `@Timeout` without a value does not compile, so no shorter form exists. A trailing comment on a code line can
 * raise a false alarm; failing on a comment is the safe direction.
 */
class HangGuardWiringTest {
	@Test
	fun `the default timeout of the build wiring reaches this test JVM`() {
		assertThat(Timeout.DEFAULT_TESTABLE_METHOD_TIMEOUT_PROPERTY_NAME)
			.isEqualTo("junit.jupiter.execution.timeout.testable.method.default")
		assertThat(System.getProperty(Timeout.DEFAULT_TESTABLE_METHOD_TIMEOUT_PROPERTY_NAME))
			.isEqualTo("$HOLD_GUARD_SECONDS s")
	}

	@Test
	fun `no test source sets a timeout of 15 s or less`() {
		val at = "@"
		val sample =
			"""
			${at}Timeout(10)
			${at}Timeout(value = 15, unit = TimeUnit.SECONDS)
			${at}org.junit.jupiter.api.Timeout(unit = TimeUnit.MILLISECONDS, value = 5_000)
			${at}Timeout(16)
			${at}Timeout(value = 1, unit = TimeUnit.MINUTES)
			 * ${at}Timeout(1)
			// ${at}Timeout(2)
			""".trimIndent()
		assertThat(shortTimeouts(sample).map { it.substringAfter('(').substringBefore(')') })
			.containsExactly(
				"10",
				"value = 15, unit = TimeUnit.SECONDS",
				"unit = TimeUnit.MILLISECONDS, value = 5_000"
			)

		val sources = File("src/test/kotlin").walk().filter { it.extension == "kt" }.toList()
		assertThat(sources.size, name = "scanned test sources").isGreaterThan(1)
		assertThat(sources.flatMap { file -> shortTimeouts(file.readText()).map { "${file.path}: $it" } }).isEmpty()
	}

	/** The `@Timeout` annotations in the code lines of [source] whose literal value is [SHORT_SECONDS] or less. */
	private fun shortTimeouts(source: String): List<String> {
		val code =
			source
				.lines()
				.filterNot { line -> COMMENT_STARTS.any { line.trimStart().startsWith(it) } }
				.joinToString("\n")
		return TIMEOUT_ANNOTATION
			.findAll(code)
			.filter { annotation ->
				val arguments = annotation.groupValues[1]
				val literal = TIMEOUT_VALUE.find(arguments)?.groupValues?.get(1)
				val value = literal?.replace("_", "")
				val unit = TIME_UNIT.find(arguments)?.value?.let(TimeUnit::valueOf) ?: TimeUnit.SECONDS
				value != null && unit.toMillis(value.toLong()) <= TimeUnit.SECONDS.toMillis(SHORT_SECONDS)
			}.map { it.value }
			.toList()
	}

	private companion object {
		const val SHORT_SECONDS = 15L
		val COMMENT_STARTS = listOf("//", "/*", "*")
		val TIMEOUT_ANNOTATION = Regex("""@(?:[\w.]+\.)?Timeout\(([^)]*)\)""")

		/** The value of the annotation: its first positional argument or `value = `, as a number literal. */
		val TIMEOUT_VALUE = Regex("""(?:^\s*|\bvalue\s*=\s*)(\d[\d_]*)""")
		val TIME_UNIT = Regex("""\b(NANOSECONDS|MICROSECONDS|MILLISECONDS|SECONDS|MINUTES|HOURS|DAYS)\b""")
	}
}
