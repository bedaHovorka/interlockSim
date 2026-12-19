/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Tripwire of Issue #1622: the operator display of a run's acts and its end reads only published values -- the frozen
 * run snapshot, the persisted end cause and the immutable acts the observers hand over -- and never a live simulation
 * object on the EDT. Its source files name no `Train`, no track or cell object and no simulation context getter
 * beyond the observer slots it installs into before the run, and none of them opens a dialog.
 */
class OperatorDisplayReadsNoTrainTripwireTest {
	private val sources =
		listOf("RunEndDisplay.kt", "RunNoticeLog.kt", "RunHealthText.kt").map {
			File("src/main/kotlin/cz/vutbr/fit/interlockSim/gui/$it")
		}

	/** Words that would mean a live simulation read, or a dialog, in the display's code (imports and calls). */
	private val forbidden =
		listOf(
			Regex("""\bimport cz\.vutbr\.fit\.interlockSim\.sim\.Train\b"""),
			Regex("""\bimport cz\.vutbr\.fit\.interlockSim\.objects\."""),
			Regex("""\bTrain\b(?!\s*#)"""),
			Regex("""\bgetTrains?\b|\btrainPositions\b|\bgetRoutingServices\b"""),
			Regex("""\bJOptionPane\b|\bJDialog\b""")
		)

	/** A KDoc or comment line: it may name what the code does not do. */
	private fun isComment(line: String): Boolean = line.trim().let { it.startsWith("*") || it.startsWith("/") }

	@Test
	fun `the operator display's sources exist`() {
		sources.forEach { assertThat(it.exists(), name = it.path).isTrue() }
	}

	@Test
	fun `the operator display reads no live train and opens no dialog`() {
		val hits =
			sources.flatMap { file ->
				file.readLines().withIndex().filterNot { (_, line) -> isComment(line) }.flatMap { (index, line) ->
					forbidden.filter { it.containsMatchIn(line) }.map { "${file.name}:${index + 1}: ${line.trim()}" }
				}
			}

		assertThat(hits).isEmpty()
	}
}
