/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1572, ruling R37 Q4): a cycle refused at translation lands in the cycle counters.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * A cycle whose decisions the translator refused at N has no drained command, so before Issue #1572 it was in no
 * cycle counter. Ruling R37 Q4 (D1): a cycle refused whole at translation is a refused cycle; a cycle with a
 * refusal at translation and a command carried out is a partial cycle; `cyclesUndrained` keeps its meaning (never
 * drained). Every cycle with a stamp or a refusal at translation lands in exactly one of applied, partial, refused
 * and stale.
 */
class TranslationRefusedCycleBucketTest {
	private val parent = HighLevelCommand.ApproveTrain("T1")

	private fun recorded(
		seq: Long,
		cycleId: Long,
		result: CommitResult
	): RecordedCommand =
		RecordedCommand.of(
			seq,
			CommandCommit(cycleId, 1L, 1L, 2L, LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L), result),
			parent
		)

	private val stale = CommitResult.Refused(Denial.Stale(DenialCode.STALE_SNAPSHOT, "stale", n = 1L, d = 4L, k = 2))
	private val refusedAtCommit = CommitResult.Refused(Denial.Plain(DenialCode.CAP_EXCEEDED_APPLY, "full"))

	@Test
	fun `every cycle with a stamp or a refusal at translation lands in exactly one bucket`() {
		val commands =
			listOf(
				recorded(0L, cycleId = 2L, CommitResult.Admitted),
				recorded(1L, cycleId = 3L, stale),
				recorded(2L, cycleId = 4L, CommitResult.Admitted),
				recorded(3L, cycleId = 5L, refusedAtCommit)
			)
		// Cycle 1: refused whole at translation. 2: a translation refusal beside a command carried out. 3: a
		// translation refusal beside a stale batch. 4: only carried out. 5: only refused at commit.
		val refusedAtTranslation = setOf(1L, 2L, 3L)

		val figures = CommandStreamFigures.of(commands, refusedAtTranslation)

		assertThat(figures.cyclesRefused, name = "refused").isEqualTo(2L)
		assertThat(figures.cyclesPartial, name = "partial").isEqualTo(1L)
		assertThat(figures.cyclesStale, name = "stale").isEqualTo(1L)
		val applied = 1L
		assertThat(figures.cyclesRefused + figures.cyclesPartial + figures.cyclesStale + applied, name = "buckets")
			.isEqualTo((commands.map { it.cycleId }.toSet() + refusedAtTranslation).size.toLong())
	}
}
