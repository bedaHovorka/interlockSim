/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.testutil

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The oracle rules of [ExcludedAutomaticsRecorder] that need no run (#1665 review): the residue check reads the
 * reservation registry too, and an E5 needs both of its predecessors (ADR part 1b §1b.3).
 */
@DisplayName("The excluded-automatics oracle: residue and two-predecessor chains (#1665 review)")
class ExcludedAutomaticsOracleTest {
	@Test
	fun `a FREE block still registered to an exited train is residue`() {
		val line = residueOf("Train #3", 120.0, emptyMap(), emptyMap(), listOf("k4"))

		assertThat(line, name = "residue line").isNotNull().contains("k4")
	}

	@Test
	fun `an exited train with nothing in the snapshot and nothing registered leaves no residue`() {
		val line = residueOf("Train #3", 120.0, mapOf("s1" to "Train #4"), mapOf("v1" to "Train #4"), emptyList())

		assertThat(line, name = "residue line").isNull()
	}

	@Test
	fun `an E5 is chained only when both its reservation command and its earlier release are`() {
		val command = Predecessor.Command(cycleId = 3, parentSeq = 0, kind = "SetRoute", train = "Train #2")
		val release = ExcludedEvent(0, ExcludedRow.E1, 1.0, "Train #1", "s1", command)
		val e5 =
			ExcludedEvent(1, ExcludedRow.E5, 2.0, "Train #1", "v1", Predecessor.Both(command, Predecessor.Event(0)))
		val record = recordOf(listOf(release, e5), setOf(command))

		assertThat(record.chainViolations(), name = "violations with both predecessors").isEmpty()
		assertThat(record.chainViolations(emptySet()), name = "violations without the command").isNotEmpty()

		val laterRelease =
			ExcludedEvent(0, ExcludedRow.E5, 2.0, "Train #1", "v1", Predecessor.Both(command, Predecessor.Event(1)))
		assertThat(
			recordOf(listOf(laterRelease), setOf(command)).chainViolations(),
			name = "violations when the release is not earlier"
		).isNotEmpty()
	}

	private fun recordOf(
		events: List<ExcludedEvent>,
		commands: Set<Predecessor.Command>
	) = ExcludedAutomaticsRecord(
		events = events,
		llmCommands = commands,
		unchained = emptyList(),
		e2OutsideRoute = emptyList(),
		residue = emptyList(),
		tornDown = emptySet(),
		notEnforcedLive = emptyList(),
		steps = 1
	)
}
