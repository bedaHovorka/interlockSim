/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * One throttle only (Issue #1618): the paced run applies its rate through `SimulationController.throttle` (the
 * pacing controller's, which goes through the run's own throttle once, pinned by `PacingControllerNeverBlocksTest`),
 * and no main source calls kDisco's `setThrottle`: two throttles would pace twice.
 *
 * A scan is a guard, not a proof: it reads code lines with line comments dropped and matches the name.
 */
@DisplayName("One throttle: no kDisco setThrottle in any main source (Issue #1618)")
class PacingOneThrottleArchitectureTest {
	private val mainRoots =
		listOf(
			"core/src/commonMain",
			"core/src/jvmMain",
			"core/src/nativeMain",
			"dispatcher-agent/src/main",
			"desktop-ui/src/main",
			"fast-sim/src/linuxX64Main"
		)

	private fun repositoryRoot(): File =
		generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

	@Test
	fun `no main source calls setThrottle`() {
		val root = repositoryRoot()
		val files =
			mainRoots
				.map { File(root, it) }
				.filter { it.isDirectory }
				.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
		val calls =
			files.flatMap { file ->
				file.readLines().withIndex().mapNotNull { (index, line) ->
					val code = line.substringBefore("//").trimStart()
					val isComment = code.startsWith("*") || code.startsWith("/*")
					if (!isComment && SET_THROTTLE.containsMatchIn(code)) "${file.relativeTo(root)}:${index + 1}" else null
				}
			}

		assertThat(files.size, name = "scanned main sources").isGreaterThan(0)
		assertThat(calls, name = "setThrottle calls").isEmpty()
	}

	private companion object {
		val SET_THROTTLE = Regex("""\bsetThrottle\s*\(""")
	}
}
