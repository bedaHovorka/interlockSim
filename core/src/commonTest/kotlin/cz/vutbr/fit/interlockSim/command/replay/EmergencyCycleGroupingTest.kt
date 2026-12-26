/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1639 review): an emergency command joins only its own cycle in the cycle counters.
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
 * [CommandStreamFigures.of] groups the commands by their cycle id (traffic-simulation-expert ruling on the #1639
 * review): an emergency command carries its own cycle's id, so it joins that cycle's bucket only. Cycle 5 is refused
 * whole and an emergency of cycle 7 was carried out: cycle 5 stays one refused cycle. Had the emergency carried a
 * tick that equals another cycle's id (the defect of the tool post stamped with its snapshot tick), it would have
 * turned that refused cycle into a partial one.
 */
class EmergencyCycleGroupingTest {
	private fun recorded(
		seq: Long,
		cycleId: Long,
		command: LowLevelCommand,
		result: CommitResult,
		postedTick: Long? = null
	): RecordedCommand =
		RecordedCommand.of(
			seq,
			CommandCommit(cycleId, 4L, 4L, 6L, command, result, emergencyPostedTick = postedTick),
			HighLevelCommand.ApproveTrain("T1")
		)

	private val refusedCycle5 =
		recorded(
			0L,
			cycleId = 5L,
			LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L),
			CommitResult.Refused(Denial.Plain(DenialCode.CAP_EXCEEDED_APPLY, "full"))
		)

	private fun emergencyOf(cycleId: Long) =
		recorded(1L, cycleId, LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L), CommitResult.Done, 5L)

	@Test
	fun `an emergency of cycle 7 leaves the refused cycle 5 refused`() {
		val figures = CommandStreamFigures.of(listOf(refusedCycle5, emergencyOf(7L)))

		assertThat(figures.cyclesRefused, name = "refused").isEqualTo(1L)
		assertThat(figures.cyclesPartial, name = "partial").isEqualTo(0L)
	}

	@Test
	fun `an emergency with the id of cycle 5 joins that cycle`() {
		val figures = CommandStreamFigures.of(listOf(refusedCycle5, emergencyOf(5L)))

		assertThat(figures.cyclesRefused, name = "refused").isEqualTo(0L)
		assertThat(figures.cyclesPartial, name = "partial").isEqualTo(1L)
	}
}
