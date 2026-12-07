/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): the run JSON form of recorded commands, and the replay's ring buffer.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.SwitchSetting
import kotlin.test.Test

class CommandCodecTest {
	private val highLevel: List<HighLevelCommand> =
		listOf(
			HighLevelCommand.ApproveTrain("Train_1"),
			HighLevelCommand.SetRoute("Train_1", "B", via = null),
			HighLevelCommand.SetRoute("Train_1", "B", via = "S1-S2a"),
			HighLevelCommand.Reroute("Train_1", "A", via = "S1-S3"),
			HighLevelCommand.CancelRoute("R4", emergency = true),
			HighLevelCommand.RenewRoute("R4"),
			HighLevelCommand.HoldTrain("Train_1", "Train_2", "k3"),
			HighLevelCommand.ReleaseHold("Train_1"),
			HighLevelCommand.NoOp(),
			HighLevelCommand.NoOp("waiting for the crossing"),
			HighLevelCommand.RequestRoute("Train_1", "zB", "A"),
			HighLevelCommand.CancelTrainRoutes("Train_1"),
			HighLevelCommand.ReservePath("Train_1", "zB", "doA1"),
			HighLevelCommand.HoldFor("Train_1", 12.5)
		)

	private val precondition =
		RoutePrecondition(
			4L,
			"S1-S2a",
			"S1",
			listOf("(1,1)-(2,1)", "(2,1)-(3,1)"),
			listOf(SwitchSetting("v1", RailSwitch.Conf.BRANCH))
		)

	private val lowLevel: List<LowLevelCommand> =
		listOf(
			LowLevelCommand.SetRoute("Train_1", "zB", "doA1", null, null, true, author = ActionAuthor.LLM, parentSeq = 0L),
			LowLevelCommand.SetRoute(
				"Train_1",
				"S1",
				"S2",
				"S1-S2a",
				precondition,
				false,
				author = ActionAuthor.LLM,
				parentSeq = 1L
			),
			// A reroute's replacement: it stays gated on the cancellation of the old route when it is replayed.
			LowLevelCommand.SetRoute(
				"Train_1",
				"S1",
				"S3",
				"S1-S3",
				precondition,
				false,
				afterReleaseOf = "R7",
				author = ActionAuthor.LLM,
				parentSeq = 1L
			),
			LowLevelCommand.ReleaseRoute("R2", ActionAuthor.RULE_FALLBACK, 2L),
			LowLevelCommand.ReleaseTrainRoutes("Train_1", null, 3L),
			LowLevelCommand.RequestTrainRoute("Train_1", "zB", "A", ActionAuthor.LLM, 0L),
			LowLevelCommand.RenewRoute("R2", ActionAuthor.LLM, 0L),
			LowLevelCommand.AdmitTrain("Train_1", ActionAuthor.LLM, 0L),
			LowLevelCommand.Hold("Train_1", HoldRelease.AfterTrainClears("Train_2", "k3"), ActionAuthor.LLM, 0L),
			LowLevelCommand.Hold("Train_1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L),
			LowLevelCommand.Hold("Train_1", HoldRelease.OnRelease, ActionAuthor.LLM, 0L),
			LowLevelCommand.Hold("Train_1", HoldRelease.ForDuration(5.0), ActionAuthor.LLM, 0L),
			LowLevelCommand.ReleaseHold("Train_1", ActionAuthor.LLM, 0L),
			LowLevelCommand.SetSwitch("v1", RailSwitch.Conf.MAIN, ActionAuthor.OPERATOR, 0L),
			LowLevelCommand.EmergencyCancel("R2", ActionAuthor.LLM, 0L),
			LowLevelCommand.EmergencyHold("Train_1", ActionAuthor.EMERGENCY_SYSTEM, 0L)
		)

	@Test
	fun `every high-level command reads back equal`() {
		highLevel.forEach { assertThat(CommandCodec.decodeHighLevel(CommandCodec.encode(it))).isEqualTo(it) }
	}

	@Test
	fun `every low-level command reads back equal with its author and parent position`() {
		lowLevel.forEach {
			assertThat(CommandCodec.decodeLowLevel(CommandCodec.encode(it), it.author, it.parentSeq)).isEqualTo(it)
		}
	}

	@Test
	fun `renaming maps every train name of a command and nothing else`() {
		val rename = { name: String -> name.replace("Train_", "Replay_") }

		assertThat(HighLevelCommand.HoldTrain("Train_1", "Train_2", "k3").renamed(rename))
			.isEqualTo(HighLevelCommand.HoldTrain("Replay_1", "Replay_2", "k3"))
		assertThat(LowLevelCommand.Hold("Train_1", HoldRelease.AfterTrainClears("Train_2", "k3"), null, 0L).renamed(rename))
			.isEqualTo(LowLevelCommand.Hold("Replay_1", HoldRelease.AfterTrainClears("Replay_2", "k3"), null, 0L))
		assertThat(
			LowLevelCommand.ReleaseRoute("R1", null, 0L).renamed(rename)
		).isEqualTo(LowLevelCommand.ReleaseRoute("R1", null, 0L))
	}

	@Test
	fun `the ring buffer keeps K plus one snapshots and finds only those`() {
		val ring = SnapshotRingBuffer()
		(1L..5L).forEach { ring.push(DispatchLoopSnapshot.EMPTY.copy(tick = it)) }

		assertThat(ring.ticks()).isEqualTo(listOf(3L, 4L, 5L))
		assertThat(ring.at(3L)?.tick).isEqualTo(3L)
		assertThat(ring.at(2L)).isNull()
	}
}
