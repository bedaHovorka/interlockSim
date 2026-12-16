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
 * Issue #1634 (SP11.13, ADR part 2 §2.4 and §2.7): the V1 decision family is retired. Every arm speaks the command
 * model (`HighLevelCommand`, the translator, `LowLevelCommand`), so no production or test source of any module, KDoc
 * included, names the retired decision type, its kind enum, its two tool-driven actuator subtypes or the translator
 * deleted in Issue #1480. The run-JSON keys and the recorded kind names are strings (`"ReleaseRoute"`, `"NoAction"`)
 * and are not matched; names that merely start with the retired one (the applier, the listener) are other identifiers.
 *
 * The forbidden names are spelled in pieces here, so this file does not match itself.
 */
class RetiredDispatchDecisionArchitectureTest {
	private val forbidden =
		listOf(
			Regex("\\bDispatch" + "Decision\\b"),
			Regex("\\bDispatch" + "DecisionKind\\b"),
			Regex("\\bSetSignal" + "Aspect\\b"),
			Regex("\\bSetSwitch" + "Position\\b"),
			Regex("\\bPathCommand" + "Translator\\b")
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
	fun `no source names the retired decision family`() {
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

	@Test
	fun `the pattern matches the retired names and not the applier or the listener`() {
		val retired = "val d: Dispatch" + "Decision = x; Dispatch" + "DecisionKind.NO_ACTION; SetSwitch" + "Position"
		val kept = "DispatchDecisionApplier(onDecisionApplied = DispatchDecisionListenerHub())"
		assertThat(forbidden.filter { it.containsMatchIn(kept) }).isEmpty()
		assertThat(forbidden.count { it.containsMatchIn(retired) }).isGreaterThan(2)
	}
}
