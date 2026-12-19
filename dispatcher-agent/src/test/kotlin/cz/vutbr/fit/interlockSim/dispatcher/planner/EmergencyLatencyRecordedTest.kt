/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.EmergencyChannel
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamFigures
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

/**
 * `EmergencyLatencyRecordedTest` (command-model ADR part 1 §4 and the named tests; Issue #1484, schema 24): every
 * command of the emergency channel is recorded with D, N and its post tick P (`emergencyPostedTick`), and a command of a
 * dispatcher cycle with D − N > 1 counts as an R9 latency breach (`emergencyLatencyBreaches`); a command of
 * `EMERGENCY_SYSTEM` belongs to no cycle and is not counted. Its record has no parent (`parentSeq` and `command`
 * `null`), and round-trips through the run JSON form.
 */
class EmergencyLatencyRecordedTest {
	private fun recorded(
		seq: Long,
		command: LowLevelCommand,
		cycle: EmergencyCycle?,
		postedTick: Long,
		drainTick: Long
	): RecordedCommand =
		RecordedCommand.of(
			seq,
			CommandCommit(
				cycle?.cycleId ?: EmergencyCycle.SYSTEM_CYCLE_ID,
				cycle?.observedTick ?: postedTick,
				cycle?.snapshotTick ?: postedTick,
				drainTick,
				command,
				CommitResult.Done,
				emergencyPostedTick = postedTick
			),
			HighLevelCommand.CancelRoute("R1", emergency = true)
		)

	private val late =
		recorded(0L, LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L), EmergencyCycle(4L, 3L, 3L), 5L, 6L)
	private val inTime =
		recorded(1L, LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L), EmergencyCycle(5L, 6L, 6L), 6L, 7L)
	private val system =
		recorded(2L, LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L), null, 9L, 10L)

	@Test
	fun `D - N, P and the breaches are recorded, a system command in none of the cycle figures`() {
		val recorder =
			DefaultDispatcherRunRecorder(
				runId = "emergency-latency",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.28, 3, "qwen2.5:7b-instruct", null)
			)
		recorder.recordCommandStream(
			CommandStreamRecording(
				header = ReplayHeader.running(0L, "<network/>", 300.0),
				requestedEndTime = 600.0,
				trains = emptyList(),
				commands = listOf(late, inTime, system),
				outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
			),
			undrainedCycles = 0L,
			refusedAtTranslation = emptySet()
		)

		val snapshot = recorder.snapshot()

		assertThat(snapshot.emergencyLatencyBreaches, name = "D - N = 3 is a breach, 1 is not").isEqualTo(1L)
		assertThat(late.drainLagFromSnapshot).isEqualTo(3L)
		val stream = checkNotNull(snapshot.commandStream).commands
		assertThat(stream.map { it.emergencyPostedTick }).containsExactly(5L, 6L, 9L)
		assertThat(stream.map { it.parentSeq }).containsExactly(0L, 0L, null)
		assertThat(stream.last().command, name = "no parent for EMERGENCY_SYSTEM").isEqualTo(null)
		assertThat((snapshot.cyclesPartial ?: 0L) + (snapshot.cyclesRefused ?: 0L)).isEqualTo(0L)
	}

	@Test
	fun `a tool post stamped with its cycle's O is a breach when D - O is over one`() {
		// Issue #1639 review: the cycle observed O = 10; the tool ran at tick 11, the drain at 12 (D - O = 2).
		val handOff = RoutingHandOff().also { it.beginCycle(10L) }
		val queue = EmergencyCommandQueue { 11L }
		queue.post(LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L), checkNotNull(handOff.claimEmergencyCycle()))
		val commit =
			LowLevelDrain(
				LowLevelCommandQueue(),
				{ _, _, _ -> CommitResult.Done },
				emergency = EmergencyChannel(queue) { _, _ -> CommitResult.Done }
			).drainAt(12L).single()
		val recorder =
			DefaultDispatcherRunRecorder(
				runId = "emergency-latency-tool",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.28, 3, "qwen2.5:7b-instruct", null)
			)

		recorder.recordCommandStream(
			CommandStreamRecording(
				header = ReplayHeader.running(0L, "<network/>", 300.0),
				requestedEndTime = 600.0,
				trains = emptyList(),
				commands = listOf(RecordedCommand.of(0L, commit, HighLevelCommand.CancelRoute("R1", emergency = true))),
				outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
			),
			undrainedCycles = 0L,
			refusedAtTranslation = emptySet()
		)

		assertThat(Triple(commit.observedTick, commit.snapshotTick, commit.emergencyPostedTick))
			.isEqualTo(Triple(10L, 10L, 11L))
		assertThat(recorder.snapshot().emergencyLatencyBreaches, name = "D - N = 2").isEqualTo(1L)
	}

	@Test
	fun `the shared breach predicate picks exactly the commands the breach figure counts (Issue 1622)`() {
		assertThat(late.isEmergencyLatencyBreach, name = "late").isTrue()
		assertThat(inTime.isEmergencyLatencyBreach, name = "in time").isFalse()
		assertThat(system.isEmergencyLatencyBreach, name = "EMERGENCY_SYSTEM").isFalse()
		val figures = CommandStreamFigures.of(listOf(late, inTime, system))
		assertThat(listOf(late, inTime, system).count { it.isEmergencyLatencyBreach }.toLong())
			.isEqualTo(figures.emergencyLatencyBreaches)
	}

	@Test
	fun `a parentless system command round-trips through its run JSON form`() {
		val record = RecordedCommandRecord.of(system)
		val json = Json.encodeToString(RecordedCommandRecord.serializer(), record)

		val back = Json.decodeFromString(RecordedCommandRecord.serializer(), json).toRecorded()

		assertThat(back).isEqualTo(system)
		assertThat(RecordedCommandRecord.of(late).toRecorded()).isEqualTo(late)
	}
}
