/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482, fix round 1, thread Asm4t remainder): a held reroute replacement counts as the denial it is reported as.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * A reroute's replacement that the drain held back because its cancellation did not complete is `NotCarried` with a
 * `PRECONDITION_CHANGED` denial, and the arm reports it as a denial. The recorded stream must count it the same way
 * in its refused and partial cycles. A duplicate skipped at the drain counts the same way (Issue #1572). A mode gate
 * drop, also `NotCarried`, is no denial (ADR part 1 §3.2) and keeps its result word.
 */
class NotCarriedRerouteCountingTest {
	private val reroute = HighLevelCommand.Reroute("Train_1", "A", via = "S1-S3")
	private val release = LowLevelCommand.ReleaseRoute("R7", ActionAuthor.LLM, 0L)
	private val replacement =
		LowLevelCommand.SetRoute(
			"Train_1",
			"S1",
			"S3",
			"S1-S3",
			precondition = null,
			afterReleaseOf = "R7",
			author = ActionAuthor.LLM,
			parentSeq = 0L
		)

	private val heldBack =
		CommitResult.NotCarried(
			Denial.PreconditionChanged(
				code = DenialCode.PRECONDITION_CHANGED,
				detail = "The replacement route for train 'Train_1' was not carried out",
				conflictAt = ConflictElement(ConflictKind.ROUTE, "R7"),
				n = 1L,
				d = 2L
			)
		)

	private fun recorded(
		seq: Long,
		cycleId: Long,
		command: LowLevelCommand,
		result: CommitResult
	): RecordedCommand = RecordedCommand.of(seq, CommandCommit(cycleId, 1L, 1L, 2L, command, result), reroute)

	@Test
	fun `a held back replacement is recorded as its denial code`() {
		assertThat(RailwayEventLog.refusalCode(heldBack)).isEqualTo("PRECONDITION_CHANGED")
		assertThat(recorded(0L, 1L, replacement, heldBack).result).isEqualTo("PRECONDITION_CHANGED")
	}

	@Test
	fun `a gate drop is not a refusal`() {
		val gateDrop = CommitResult.NotCarried(Denial.Plain(DenialCode.DROPPED_INVALID, "dropped by the mode gate"))

		assertThat(RailwayEventLog.refusalCode(gateDrop)).isNull()
	}

	/**
	 * Issue #1572 (ruling R37, B1): a duplicate skipped at the drain is not a command carried out. The arm reports it
	 * as a `ROUTE_ALREADY_HELD_TO_SAME_TARGET` denial, so the stream records it under that code and counts it in its
	 * refused and partial cycles (ADR part 1 §3.2, amendment of 2026-12-08), though the code is PRE_CHECK.
	 */
	@Test
	fun `a duplicate skip is recorded as its denial code and refuses its cycle`() {
		val duplicate =
			CommitResult.NotCarried(Denial.Plain(DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET, "applied already"))
		val skipped = recorded(0L, 1L, replacement, duplicate)

		assertThat(RailwayEventLog.refusalCode(duplicate)).isEqualTo("ROUTE_ALREADY_HELD_TO_SAME_TARGET")
		assertThat(skipped.result).isEqualTo("ROUTE_ALREADY_HELD_TO_SAME_TARGET")
		assertThat(CommandStreamFigures.of(listOf(skipped)).cyclesRefused, name = "refused cycles").isEqualTo(1L)
	}

	/**
	 * Issue #1484 (ruling E3): an emergency stop of an entered route keeps the refused release as its code, so the
	 * stream records it as that denial, not as the success word `EmergencyStopped`, and counts it as a refusal.
	 */
	@Test
	fun `an emergency stop of an entered route is recorded as its refused release`() {
		val stopped =
			CommitResult.EmergencyStopped("zA", Denial.Plain(DenialCode.RELEASE_REFUSED, "the train stands on the route"))
		val emergency = LowLevelCommand.EmergencyCancel("R7", ActionAuthor.EMERGENCY_SYSTEM, 0L)
		val recordedStop = RecordedCommand.of(0L, CommandCommit(1L, 1L, 1L, 2L, emergency, stopped), null)

		assertThat(RailwayEventLog.refusalCode(stopped)).isEqualTo("RELEASE_REFUSED")
		assertThat(recordedStop.result).isEqualTo("RELEASE_REFUSED")
		assertThat(CommandStreamFigures.of(listOf(recordedStop)).cyclesRefused, name = "refused cycles").isEqualTo(1L)
	}

	@Test
	fun `a reroute whose cancellation was refused and whose replacement was held back is a refused cycle`() {
		val refusedRelease = CommitResult.Refused(Denial.Plain(DenialCode.DROPPED_INVALID, "no such route"))
		val commands = listOf(recorded(0L, 1L, release, refusedRelease), recorded(1L, 1L, replacement, heldBack))

		val figures = CommandStreamFigures.of(commands)

		assertThat(figures.cyclesRefused, name = "refused cycles").isEqualTo(1L)
		assertThat(figures.cyclesPartial, name = "partial cycles").isEqualTo(0L)
	}

	@Test
	fun `a reroute whose cancellation was carried out and whose replacement was held back is a partial cycle`() {
		val commands = listOf(recorded(0L, 1L, release, CommitResult.Done), recorded(1L, 1L, replacement, heldBack))

		val figures = CommandStreamFigures.of(commands)

		assertThat(figures.cyclesPartial, name = "partial cycles").isEqualTo(1L)
		assertThat(figures.cyclesRefused, name = "refused cycles").isEqualTo(0L)
	}
}
