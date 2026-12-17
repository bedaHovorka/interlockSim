/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test

/**
 * The skipped-trains note of the next cycle message (Issue #1413, agent-architect 2026-12-08): it names only the trains
 * whose NEXT SECTION was offered and that got no command, at most five lines then "and n more", and it states a fact
 * and a count of silent cycles, never a cause and never the idle bound. Trains are sorted by id so a replay renders
 * the same text (traffic-simulation-expert ruling).
 */
class SkippedTrainsNoteTest {
	@Test
	fun `a fresh note renders nothing`() {
		assertThat(SkippedTrainsNote().renderPromptBlock()).isEmpty()
	}

	@Test
	fun `a cycle that skipped no offered train renders nothing, whatever the silent count`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = emptySet(), silent = true)
		note.recordCycle(skippedTrainIds = emptySet(), silent = true)

		assertThat(note.renderPromptBlock()).isEmpty()
	}

	@Test
	fun `a silent cycle names its skipped trains sorted by id and the count of silent cycles in a row`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T3"), silent = true)
		note.recordCycle(skippedTrainIds = setOf("T2", "T1"), silent = true)

		assertThat(note.renderPromptBlock()).isEqualTo(
			"=== TRAINS WITH NO ACCEPTED ROUTE REQUEST IN THE PREVIOUS CYCLE ===\n" +
				"Their NEXT SECTION was offered and no route request was accepted for them:\n" +
				"- T1\n" +
				"- T2\n" +
				"Cycles in a row without any command: 2\n"
		)
	}

	@Test
	fun `more than five trains are cut to five lines and an and-n-more line`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = (1..8).map { "T$it" }.toSet(), silent = true)

		val block = note.renderPromptBlock()

		assertThat(block).contains("- T1\n- T2\n- T3\n- T4\n- T5\nand 3 more\n")
		assertThat(block).doesNotContain("- T6")
	}

	@Test
	fun `a cycle that acted resets the silent count and drops the count line`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T1"), silent = true)
		note.recordCycle(skippedTrainIds = setOf("T2"), silent = false)

		val block = note.renderPromptBlock()

		assertThat(block).contains("- T2\n")
		assertThat(block).doesNotContain("T1")
		assertThat(block).doesNotContain("Cycles in a row")
	}

	@Test
	fun `a cycle with no cycle message keeps the trains and adds to the silent count`() {
		// A breaker skip or an agent-creation failure showed the model nothing, so it offered nothing: the trains of the
		// last cycle message stay, and the silence is counted.
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T1"), silent = true)
		note.recordCycle(skippedTrainIds = null, silent = true)

		assertThat(note.renderPromptBlock()).contains("- T1\nCycles in a row without any command: 2\n")
	}

	@Test
	fun `the note names no cause and no idle bound`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T1"), silent = true)

		val block = note.renderPromptBlock().lowercase()

		listOf("timeout", "exception", "breaker", "idle", "watchdog", "bound", "because").forEach {
			assertThat(block, name = "the word '$it'").doesNotContain(it)
		}
	}

	@Test
	fun `the cycle history carries one note shared by its writer and its reader, also when the history is disabled`() {
		val history = CycleHistory(capacity = 0)
		history.skippedTrainsNote.recordCycle(skippedTrainIds = setOf("T1"), silent = true)

		assertThat(history.skippedTrainsNote.renderPromptBlock()).contains("- T1")
		assertThat(history.renderPromptBlock()).isEmpty()
	}
}
