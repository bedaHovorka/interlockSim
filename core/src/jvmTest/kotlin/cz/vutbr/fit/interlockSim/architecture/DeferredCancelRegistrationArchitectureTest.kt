/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.architecture

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isGreaterThan
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Issue #1664 (ruling of the traffic-simulation-expert, 2026-12-14, fork 2 (A)): only a dispatcher's cancel is
 * completed by the kernel's time release, so only the command executor registers a deferred cancel -- after a deferred
 * `ReleaseTrainRoutes`, `ReleaseRoute` or `EmergencyCancel`. The sweeper and the expiry retry their own deferrals and
 * never register one; no other code does either.
 *
 * Pinned in two steps: the port's `registerDeferredTrainCancel` / `registerDeferredRouteCancel` are called only by
 * `NetworkCommandExecutor`, and the kernel's `rememberDeferredTrainCancel` / `rememberDeferredRouteCancel` only by the
 * port, `DefaultNetworkActuatorPort`. Declarations (`fun ...(`) are not calls.
 *
 * Scanned: every main source set (`src/main`, `src/<target>Main`) of every module, `:core-test`'s shared fixtures
 * included. The method names are spelled in pieces here, so this file does not match itself. It runs through its own
 * task `:core:deferredCancelRegistrationCheck` (excluded from `jvmTest`, which that task finalizes), which declares every
 * module's `src/` trees as inputs, like `RenewRouteProducerArchitectureTest`.
 */
class DeferredCancelRegistrationArchitectureTest {
	private val portCall = Regex("\\bregisterDeferred" + "(Train|Route)Cancel\\(")
	private val kernelCall = Regex("\\brememberDeferred" + "(Train|Route)Cancel\\(")
	private val declaration = Regex("\\bfun\\s+(register|remember)Deferred" + "(Train|Route)Cancel\\(")

	/** The repository root: the test runs with `core/` as its working directory. */
	private val root: File =
		listOf(File(".."), File("."))
			.map { it.canonicalFile }
			.first { File(it, "settings.gradle.kts").isFile }

	private fun isMainSourceSet(dir: File): Boolean = dir.name == "main" || dir.name.endsWith("Main")

	private fun scannedSources(): List<File> =
		listOf("core", "core-test", "dispatcher-agent", "desktop-ui", "fast-sim")
			.map { File(root, "$it/src") }
			.filter { it.isDirectory }
			.flatMap { src -> src.listFiles().orEmpty().filter { it.isDirectory && isMainSourceSet(it) } }
			.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

	private fun callers(call: Regex): List<String> =
		scannedSources()
			.filter { file ->
				file.readLines().any { line -> !declaration.containsMatchIn(line) && call.containsMatchIn(line) }
			}.map { it.relativeTo(root).invariantSeparatorsPath }

	@Test
	fun `only the command executor registers a deferred cancel`() {
		assertThat(scannedSources().size, name = "Kotlin sources scanned").isGreaterThan(500)
		assertThat(callers(portCall)).containsExactlyInAnyOrder(
			"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/NetworkCommandExecutor.kt"
		)
	}

	@Test
	fun `only the actuator port hands a deferred cancel to the kernel`() {
		assertThat(callers(kernelCall)).containsExactlyInAnyOrder(
			"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/ports/DefaultNetworkActuatorPort.kt"
		)
	}
}
