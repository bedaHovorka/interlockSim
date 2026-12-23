/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1788): the recorded ticks of a command and the drain window of a recording.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import kotlin.test.Test

/**
 * [RecordedCommand] takes only ticks a live run can stamp (D >= 1; P in {D-1, D}), and
 * [CommandStreamRecording.commandsOutsideDrainWindow] names the records a replay cannot feed (Issue #1788).
 */
class RecordedDrainWindowTest {
	@Test
	fun `a drain tick before the first control step is rejected`() {
		assertFailure { record(drainTick = 0L) }.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun `the first control step is a drain tick`() {
		assertThat(record(drainTick = 1L).drainTick).isEqualTo(1L)
	}

	@Test
	fun `a post tick of the drain tick or the tick before it is taken`() {
		assertThat(record(drainTick = 5L, postedTick = 4L).emergencyPostedTick).isEqualTo(4L)
		assertThat(record(drainTick = 5L, postedTick = 5L).emergencyPostedTick).isEqualTo(5L)
	}

	@Test
	fun `a post tick earlier than the tick before the drain is rejected`() {
		assertFailure { record(drainTick = 5L, postedTick = 3L) }.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun `a post tick after the drain tick is rejected`() {
		assertFailure { record(drainTick = 5L, postedTick = 6L) }.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun `tick k fires at k minus 1 control steps`() {
		val header = ReplayHeader.running(0L, "<network/>", 300.0)

		assertThat(header.tickSimTime(1L)).isEqualTo(0.0)
		assertThat(header.tickSimTime(11L)).isEqualTo(20.0)
	}

	/** End time 20 at the 2 s control step: the control steps are ticks 1 to 11, at t = 0 to 20. */
	@Test
	fun `every record drained after the last control step is outside the drain window`() {
		val last = record(seq = 0L, drainTick = 11L)
		val lateRouted = record(seq = 1L, drainTick = 12L)
		val lateEmergency = record(seq = 2L, drainTick = 12L, postedTick = 12L)
		val recording =
			CommandStreamRecording(
				header = ReplayHeader.running(0L, "<network/>", 300.0),
				requestedEndTime = 20.0,
				trains = emptyList(),
				commands = listOf(last, lateRouted, lateEmergency),
				outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
			)

		assertThat(recording.commandsOutsideDrainWindow()).containsExactly(lateRouted, lateEmergency)
	}

	private fun record(
		drainTick: Long,
		seq: Long = 0L,
		postedTick: Long? = null
	) = RecordedCommand(
		seq = seq,
		cycleId = 1L,
		observedTick = 0L,
		snapshotTick = 0L,
		drainTick = drainTick,
		author = ActionAuthor.LLM,
		parentSeq = 0L,
		parent = HighLevelCommand.ApproveTrain("T1"),
		command = LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L),
		result = "Admitted",
		emergencyPostedTick = postedTick
	)
}
