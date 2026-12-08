/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Issue #1483 (ADR part 2 §2.5): the hold decision is retired. No production or test source of any module names
 * the retired decision subtype, its decision kind or its applier branch. The hold stays as the low-level
 * `Hold(train, HoldRelease)` on `TrainLifecyclePort`; `ConflictResolution.HoldTrain` is a different type and is
 * not matched.
 *
 * The forbidden names are spelled in pieces here, so this file does not match itself.
 */
class RetiredHoldDecisionArchitectureTest {
	private val forbidden =
		listOf(
			Regex("\\bDispatchDecision" + "\\.HoldTrain\\b"),
			Regex("\\bDispatchDecisionKind" + "\\.HOLD_TRAIN\\b"),
			Regex("\\bHOLD_" + "TRAIN\\("),
			Regex("\\bapplyHold" + "Train\\b")
		)

	/** The repository root: the test runs with `core/` as its working directory. */
	private val root: File =
		listOf(File(".."), File("."))
			.map { it.canonicalFile }
			.first { File(it, "settings.gradle.kts").isFile }

	private fun sources(): List<File> =
		listOf("core", "core-test", "dispatcher-agent", "desktop-ui", "fast-sim")
			.map { File(root, "$it/src") }
			.filter { it.isDirectory }
			.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

	@Test
	fun `no source names the retired hold decision`() {
		val files = sources()
		val hits =
			files.flatMap { file ->
				file.readLines().withIndex().filter { (_, line) -> forbidden.any { it.containsMatchIn(line) } }.map {
					"${file.relativeTo(root)}:${it.index + 1}: ${it.value.trim()}"
				}
			}

		assertThat(files.size, name = "Kotlin sources scanned").isGreaterThan(1000)
		assertThat(hits).isEmpty()
	}
}
