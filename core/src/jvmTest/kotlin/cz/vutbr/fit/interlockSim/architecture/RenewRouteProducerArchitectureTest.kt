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
 * Issue #1589 row (a), railway-civil-engineer 2026-12-08: "a renewal never hides a forgotten route". One command
 * renews one route id, and no code renews by itself: not the translator on its own initiative, the applier, a hold,
 * the sweeper or a control arm. So the only production producer of a `LowLevelCommand.RenewRoute` is the
 * translation of a dispatcher's `HighLevelCommand.RenewRoute` (`RouteIdTranslation.renew`); the replay codec may
 * decode a recorded one (`CommandCodec`), which produces nothing new.
 *
 * Scanned: every main source set (`src/main`, `src/<target>Main`) of every module, `:core-test`'s shared fixtures
 * included. The constructor name is spelled in pieces here, so this file does not match itself.
 *
 * It runs through its own task `:core:renewRouteProducerCheck` (excluded from `jvmTest`, which that task finalizes),
 * which declares every module's `src/` trees as inputs, like `ArmCommandExecutionFactoryArchitectureTest`.
 */
class RenewRouteProducerArchitectureTest {
	/**
	 * A construction of the low-level command, also the short form after an import of the nested class. A qualified
	 * `HighLevelCommand.RenewRoute(` (a dispatcher's command) does not match: the short form must not follow a dot.
	 */
	private val construction = Regex("\\bLowLevelCommand\\.Renew" + "Route\\(|(?<![.\\w])Renew" + "Route\\(")

	/** The class declaration `data class RenewRoute(` is not a construction. */
	private val declaration = Regex("\\bclass\\s+Renew" + "Route\\(")

	/** The repository root: the test runs with `core/` as its working directory. */
	private val root: File =
		listOf(File(".."), File("."))
			.map { it.canonicalFile }
			.first { File(it, "settings.gradle.kts").isFile }

	private val allowed =
		setOf(
			"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/translate/RouteIdTranslation.kt",
			"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/replay/CommandCodec.kt"
		)

	private fun isMainSourceSet(dir: File): Boolean = dir.name == "main" || dir.name.endsWith("Main")

	private fun scannedSources(): List<File> =
		listOf("core", "core-test", "dispatcher-agent", "desktop-ui", "fast-sim")
			.map { File(root, "$it/src") }
			.filter { it.isDirectory }
			.flatMap { src -> src.listFiles().orEmpty().filter { it.isDirectory && isMainSourceSet(it) } }
			.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

	private fun producesRenewal(line: String): Boolean =
		!declaration.containsMatchIn(line) && construction.containsMatchIn(line)

	@Test
	fun `only the translation of a renew_route command and the replay decoder build a low-level RenewRoute`() {
		val files = scannedSources()
		val producers =
			files
				.filter { file -> file.readLines().any(::producesRenewal) }
				.map { it.relativeTo(root).invariantSeparatorsPath }

		assertThat(files.size, name = "Kotlin sources scanned").isGreaterThan(500)
		assertThat(producers).containsExactlyInAnyOrder(*allowed.toTypedArray())
	}
}
