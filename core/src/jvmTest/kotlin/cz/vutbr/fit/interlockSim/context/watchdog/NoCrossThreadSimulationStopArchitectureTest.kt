/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.watchdog

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * No kDisco `Simulation.stop()` from outside the simulation thread (Issue #1485, ruling R7): kDisco's
 * `stopRequested` is not volatile, so a stop from another thread may never be seen. The run watchdog stops a run
 * only by cancelling its job (trigger 1) or from the simulation thread (trigger 2).
 *
 * - (a) Across every main source set, a `stop()` on a kDisco `Simulation` (a receiver named `sim`, `simulation` or
 *   `kernel`) appears only in `DefaultSimulationContext.stopOnProcessFailure`, `DefaultSimulationContext.stop` and
 *   `DefaultSimulationContext.endRunByWatchdog`.
 * - (b) The watchdog package (`context/watchdog`) contains no `.stop(`, `errorStop`, `requestPause` or `interrupt`.
 * - (c) That a fire calls only `cancelRun`, `engineStallSink` and `exitAction` is pinned by
 *   `WatchdogBudgetFakeTimeTest`, which records every effect of the guard in order.
 *
 * **A scan is a guard, not a full proof.** It reads code lines with comments and string literals stripped and
 * matches names, not types: a `Simulation` held under another name, a call split over two lines, or a stop reached
 * through a helper slips past it. In particular it does not follow the indirect path: a `SimulationContext.stop()`
 * or `env.stop()` call reaches `DefaultSimulationContext.stop` (an allowed site) from whatever thread makes it, and
 * the scan does not check those callers' threads. It catches the likely regression -- a `stop()` added to the watchdog or a new
 * cross-thread stop site -- cheaply and with no thread timing; code review still applies.
 */
@DisplayName("No cross-thread Simulation.stop() (architecture tripwire, Issue #1485)")
class NoCrossThreadSimulationStopArchitectureTest {
	private companion object {
		/**
		 * Main source roots: the canonical repository-relative path mapped to its spelling when Gradle runs the
		 * tests from the `core` directory. Hand-listed: a new module or source set must be added here.
		 */
		val SOURCE_ROOTS =
			mapOf(
				"core/src/commonMain/kotlin" to "src/commonMain/kotlin",
				"core/src/jvmMain/kotlin" to "src/jvmMain/kotlin",
				"core/src/nativeMain/kotlin" to "src/nativeMain/kotlin",
				"core-test/src/commonMain/kotlin" to "../core-test/src/commonMain/kotlin",
				"core-test/src/jvmMain/kotlin" to "../core-test/src/jvmMain/kotlin",
				"dispatcher-agent/src/main/kotlin" to "../dispatcher-agent/src/main/kotlin",
				"desktop-ui/src/main/kotlin" to "../desktop-ui/src/main/kotlin",
				"fast-sim/src/linuxX64Main/kotlin" to "../fast-sim/src/linuxX64Main/kotlin"
			)

		const val CONTEXT_FILE =
			"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/context/DefaultSimulationContext.kt"
		const val WATCHDOG_PACKAGE = "core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/context/watchdog/"

		/**
		 * The functions of [CONTEXT_FILE] allowed to call `Simulation.stop()`: each one runs on the simulation thread
		 * or is the GUI's stop.
		 */
		val ALLOWED_STOP_SITES: Set<String> =
			setOf(
				"$CONTEXT_FILE#stopOnProcessFailure",
				"$CONTEXT_FILE#stop",
				"$CONTEXT_FILE#endRunByWatchdog"
			)

		val SIMULATION_STOP = Regex("""\b(sim|simulation|kernel)\??\.stop\s*\(""")
		val FUNCTION_DECLARATION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:\w+\.)?(\w+)\s*\(""")

		/**
		 * kDisco's stop flag (Issue #1586): a user stop and a process failure set the same flag, so the two guards of
		 * `DefaultSimulationContext` decide by the host's own end cause (`FirstRunEnd`) and nothing asks the flag.
		 */
		val IS_STOP_REQUESTED = Regex("""\bisStopRequested\s*\(""")
		val WATCHDOG_FORBIDDEN = Regex("""\.stop\s*\(|\berrorStop\b|\brequestPause\b|\binterrupt\b""")

		/** Every main source file as `label/…` → its code lines. */
		val SCANNED_SOURCES: Map<String, List<String>> by lazy {
			SOURCE_ROOTS
				.flatMap { (label, spelling) ->
					val root = File(spelling)
					if (!root.isDirectory) return@flatMap emptyList()
					SourceScan.kotlinFiles(root).map { file ->
						label + "/" + file.relativeTo(root).invariantSeparatorsPath to SourceScan.codeLines(file.readLines())
					}
				}.toMap()
		}

		/** Each `Simulation.stop()` call of [code] as `file#enclosing function` (the nearest `fun` above it). */
		fun stopSites(
			file: String,
			code: List<String>
		): List<String> {
			var function = "<top level>"
			return code.mapNotNull { line ->
				FUNCTION_DECLARATION.find(line)?.let { function = it.groupValues[1] }
				if (SIMULATION_STOP.containsMatchIn(line)) "$file#$function" else null
			}
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("the core main roots and the watchdog package are scanned")
	fun scansTheSources() {
		assertThat(SCANNED_SOURCES.keys.count { it.startsWith("core/src/commonMain/kotlin/") }, "core commonMain")
			.isGreaterThan(0)
		assertThat(SCANNED_SOURCES.keys.count { it.startsWith(WATCHDOG_PACKAGE) }, "watchdog package").isGreaterThan(0)
		assertThat(SCANNED_SOURCES.containsKey(CONTEXT_FILE), "DefaultSimulationContext").isTrue()
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("(a) Simulation.stop() is called only from the allowed functions of DefaultSimulationContext")
	fun simulationStopOnlyAtAllowedSites() {
		val sites = SCANNED_SOURCES.flatMap { (file, code) -> stopSites(file, code) }.toSet()

		assertThat(sites, "Simulation.stop() call sites").isEqualTo(ALLOWED_STOP_SITES)
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("(b) the watchdog package neither stops, pauses nor interrupts")
	fun watchdogPackageHasNoStop() {
		val offending =
			SCANNED_SOURCES
				.filterKeys { it.startsWith(WATCHDOG_PACKAGE) }
				.flatMap { (file, code) -> code.filter(WATCHDOG_FORBIDDEN::containsMatchIn).map { "$file: ${it.trim()}" } }

		assertThat(offending, "stop, errorStop, requestPause or interrupt in the watchdog package").isEmpty()
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("(d) no main source asks kDisco isStopRequested(): the host's end cause decides (Issue #1586)")
	fun noIsStopRequestedCaller() {
		val callers =
			SCANNED_SOURCES.flatMap { (file, code) ->
				code.filter(IS_STOP_REQUESTED::containsMatchIn).map { "$file: ${it.trim()}" }
			}

		assertThat(callers, "isStopRequested() callers").isEmpty()
	}

	@Test
	@DisplayName("the scanner attributes a stop to its function and ignores comments")
	fun scannerSeesCallsInTheirFunction() {
		val code =
			SourceScan.codeLines(
				listOf(
					"\tprivate fun stopOnProcessFailure(process: Process) {",
					"\t\tsimulation?.stop()",
					"\t}",
					"\tfun other() {",
					"\t\t// sim.stop() in a comment is not a call",
					"\t\tval x = \"sim.stop()\"",
					"\t}"
				)
			)

		assertThat(stopSites("F", code)).isEqualTo(listOf("F#stopOnProcessFailure"))
		assertThat(WATCHDOG_FORBIDDEN.containsMatchIn("\t\tThread.currentThread().interrupt()"), "interrupt").isTrue()
		assertThat(WATCHDOG_FORBIDDEN.containsMatchIn("\t\tguard.close()"), "close").isFalse()
	}
}
