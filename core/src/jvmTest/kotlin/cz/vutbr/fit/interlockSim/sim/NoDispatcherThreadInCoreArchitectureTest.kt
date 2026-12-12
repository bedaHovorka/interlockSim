/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `:core` starts no dispatcher thread (Issue #1585): the lifecycle of that thread moved to the dispatcher runtime of
 * `:dispatcher-agent`, which the host starts before the run and stops after it. `ShuntingLoop.agentDriverAction`
 * and the `platformStartDaemonThread` expect/actual are gone; this scan of the code lines (comments and string
 * literals stripped) of every `:core` main source set keeps them gone.
 */
@DisplayName(":core starts no dispatcher thread (architecture tripwire, #1585)")
class NoDispatcherThreadInCoreArchitectureTest {
	private companion object {
		/** The `:core` main source roots as Gradle runs the tests from the `core` directory. */
		val CORE_MAIN_ROOTS = listOf("src/commonMain/kotlin", "src/jvmMain/kotlin", "src/nativeMain/kotlin")

		val REMOVED_NAMES = Regex("""\b(agentDriverAction|platformStartDaemonThread)\b""")
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("no core main source declares or calls agentDriverAction or platformStartDaemonThread")
	fun coreHasNoDispatcherThread() {
		val files = CORE_MAIN_ROOTS.map(::File).filter { it.isDirectory }.flatMap { SourceScan.kotlinFiles(it) }
		val offending =
			files.flatMap { file ->
				SourceScan.codeLines(file.readLines()).filter { REMOVED_NAMES.containsMatchIn(it) }.map { "${file.path}: $it" }
			}

		assertThat(files.size, "core main files scanned").isGreaterThan(0)
		assertThat(offending, "lines naming the removed dispatcher thread").isEmpty()
	}
}
