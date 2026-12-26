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
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Issue #1582: the command executor and the hold port of an arm are built in one place, the factory file
 * `command/ArmCommandExecution.kt` (`armCommandExecution`, and `commandExecutorWithoutContext` for a caller with
 * no simulation context). Before it, the executor and the hold port were assembled by hand at every arm wiring,
 * and one copy had drifted (PR #1568: the scripted twin and the lagged seam had no hold port).
 *
 * Scanned: every main source set (`src/main`, `src/<target>Main`) of every module, `:core-test`'s shared
 * fixtures included, and the scripted queue run of the `:dispatcher-agent` tests (`ScriptedQueueRun.kt`), the
 * fifth wiring site. A unit test of the executor or the port itself may still construct it directly.
 *
 * Issue #1798: the same guard covers the hand-rolled `ArmLoopHooks(` wiring. The factory file is exempt, and so
 * are the two spellings in main code that the factory serves: the `ShuntingLoop` wiring member (which hand-rolls
 * them for the factory, from `sim/`) and the desktop agent wiring until its collapse (Issue #1802). A KDoc or
 * line-comment sample is not a construction.
 *
 * The constructor names are spelled in pieces here, so this file does not match itself.
 *
 * It runs through its own task `:core:armCommandExecutionFactoryCheck` (excluded from `jvmTest`, which that task
 * finalizes), which declares every module's `src/` trees as inputs: a construction added in another module alone
 * cannot leave the guard up to date or cached (Issue #1582 review).
 */
class ArmCommandExecutionFactoryArchitectureTest {
	private val constructions =
		listOf(
			Regex("\\bNetworkCommand" + "Executor\\("),
			Regex("\\bDefaultTrainLifecycle" + "Port\\("),
			Regex("\\bArmLoop" + "Hooks\\(")
		)

	/** The `ArmLoopHooks(` wiring in main code that the factory serves; the desktop site goes with Issue #1802. */
	private val hookSpellingSites =
		listOf(
			"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/SynchronousDispatcherWiring.kt",
			"desktop-ui/src/main/kotlin/cz/vutbr/fit/interlockSim/AgentArmCommandExecution.kt"
		)

	/** The class declaration `class NetworkCommandExecutor(` is not a construction. */
	private val declaration = Regex("\\bclass\\s+NetworkCommand" + "Executor\\(")

	/** The repository root: the test runs with `core/` as its working directory. */
	private val root: File =
		listOf(File(".."), File("."))
			.map { it.canonicalFile }
			.first { File(it, "settings.gradle.kts").isFile }

	private val factoryFile = "core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/ArmCommandExecution.kt"

	private val scriptedQueueRun =
		"dispatcher-agent/src/test/kotlin/cz/vutbr/fit/interlockSim/dispatcher/testutil/ScriptedQueueRun.kt"

	private fun isMainSourceSet(dir: File): Boolean = dir.name == "main" || dir.name.endsWith("Main")

	private fun scannedSources(): List<File> {
		val mainSources =
			listOf("core", "core-test", "dispatcher-agent", "desktop-ui", "fast-sim")
				.map { File(root, "$it/src") }
				.filter { it.isDirectory }
				.flatMap { src -> src.listFiles().orEmpty().filter { it.isDirectory && isMainSourceSet(it) } }
				.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
		return mainSources + File(root, scriptedQueueRun)
	}

	@Test
	fun `only the factory constructs the command executor and the hold port`() {
		val files = scannedSources()
		val hits =
			files
				.filter { it.relativeTo(root).invariantSeparatorsPath != factoryFile }
				.filter { it.relativeTo(root).invariantSeparatorsPath !in hookSpellingSites }
				.flatMap { file ->
					file
						.readLines()
						.withIndex()
						.filter { (_, line) ->
							val comment = line.trimStart().startsWith("*") || line.trimStart().startsWith("//")
							!comment && !declaration.containsMatchIn(line) && constructions.any { it.containsMatchIn(line) }
						}.map { "${file.relativeTo(root)}:${it.index + 1}: ${it.value.trim()}" }
				}

		assertThat(files.size, name = "Kotlin sources scanned").isGreaterThan(500)
		assertThat(File(root, scriptedQueueRun).isFile, name = "ScriptedQueueRun.kt exists").isTrue()
		assertThat(hits).isEmpty()
	}
}
