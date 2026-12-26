/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.GeneratedTrains
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Issue #1581: a lagged run whose give-way hold is judged at D on the state after the earlier commands of the
 * drain replays byte-equal (ADR part 1 §6). The hold port of the recording and of the replay reads the drain
 * state the same way, so the hold's commit and everything after it repeat.
 *
 * A MECHANISM pin, not a verdict-flip pin: with the built table both reads accept the recorded holds, so no
 * compared railway event changes - the flips are pinned at the port level in `HoldFarSideDrainStateTest` (with
 * the empty table the translator refuses at N, so a flip recording is not constructible). The replay header pins
 * no hold-semantics version, so a persisted off-tree recording of a flip case would need re-recording.
 *
 * The crossing of `HoldFarSideDrainStateTest` on `vyhybna.xml`, as high-level commands with the #1471 route table
 * (with the empty table the translator refuses every `hold_train` at N: no `clear_of` is a known name): T (the
 * second generated train) stops at `doB2`, X (the first) is admitted at `B` and is given its way to `A` over
 * `vA`; T is held for X clear of `vA`, then sent on to `B` once X has left.
 */
class HoldFarSideReplayByteEqualTest : CommonKoinTestBase() {
	private val runs =
		LaggedReplayRuns(
			newContext = { CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked() },
			networkXml = NetworkResources.VYHYBNA_XML,
			routeTable = { context: DefaultSimulationContext -> RouteTableBuilder.build(context) }
		)

	/**
	 * The crossing; [cancelFirst]: X's route `doA1 -> A` is set, then cancelled in the hold's batch and set again
	 * three cycles later; otherwise both of X's routes are set in the hold's batch, before the hold.
	 */
	private fun crossing(cancelFirst: Boolean): HighLevelCommandSource {
		val trains = GeneratedTrains()
		var stage = 0
		var heldAt = 0L
		return HighLevelCommandSource { observation ->
			trains.observe(observation)
			val commands = if (trains.count < 2) emptyList() else step(stage, observation, trains, cancelFirst, heldAt)
			if (commands.isNotEmpty()) {
				stage++
				if (commands.any { it is HighLevelCommand.HoldTrain }) heldAt = observation.tick
			}
			commands
		}
	}

	private fun step(
		stage: Int,
		observation: DispatchLoopSnapshot,
		trains: GeneratedTrains,
		cancelFirst: Boolean,
		heldAt: Long
	): List<HighLevelCommand> {
		val x = trains.nameOf(1)
		val t = trains.nameOf(2)
		val routes = observation.snapshot.routes
		val ofT = routes.filter { it.trainId == t }
		val hold = HighLevelCommand.HoldTrain(t, forTrain = x, clearOf = "vA")
		val toA = HighLevelCommand.ReservePath(x, "doA1", "A")
		return when {
			stage == 0 -> {
				listOf(HighLevelCommand.ApproveTrain(t))
			}

			stage == 1 && ofT.isNotEmpty() -> {
				listOf(HighLevelCommand.ReservePath(t, "zA", "doB2"))
			}

			stage == 2 && ofT.size == 1 && ofT.single().fromName == "zA" && ofT.single().innerPointNames.isEmpty() -> {
				listOf(HighLevelCommand.ApproveTrain(x))
			}

			stage == 3 && routes.any { it.trainId == x } && cancelFirst -> {
				listOf(HighLevelCommand.ReservePath(x, "zB", "doA1"), toA)
			}

			stage == 3 && routes.any { it.trainId == x } -> {
				listOf(HighLevelCommand.ReservePath(x, "zB", "doA1"), toA, hold)
			}

			stage == 4 && cancelFirst && toAOf(observation, x) != null -> {
				listOf(HighLevelCommand.CancelRoute(checkNotNull(toAOf(observation, x))), hold)
			}

			stage == 5 && cancelFirst && observation.tick >= heldAt + RESET_AFTER_TICKS -> {
				listOf(toA)
			}

			stage == (if (cancelFirst) 6 else 4) && observation.snapshot.trainPerception(x) == null -> {
				listOf(HighLevelCommand.ReservePath(t, "doB2", "B"))
			}

			else -> {
				emptyList()
			}
		}
	}

	/** The id of X's live route `doA1 -> A`, once the snapshot shows it. */
	private fun toAOf(
		observation: DispatchLoopSnapshot,
		x: String
	): String? =
		observation.snapshot.routes
			.firstOrNull { it.trainId == x && it.fromName == "doA1" }
			?.routeId

	private fun assertReplaysEqual(
		cancelFirst: Boolean,
		expectedHold: String
	) {
		val recording = runs.record(crossing(cancelFirst), lag = LAG)

		val holds = recording.commands.filter { it.command is LowLevelCommand.Hold }.map { it.result }
		assertThat(holds, name = "the recorded hold").containsExactly(expectedHold)
		assertThat(runs.replay(recording), name = "verdict").isInstanceOf(ReplayVerdict.Equal::class)
	}

	@Test
	fun `a hold judged after a cancel earlier in its drain replays byte-equal`() =
		assertReplaysEqual(cancelFirst = true, expectedHold = "Held")

	@Test
	fun `a hold judged after routes set earlier in its drain replays byte-equal`() =
		assertReplaysEqual(cancelFirst = false, expectedHold = "Held")

	private companion object {
		/** The drain lag D - N of the recorded runs, in control steps. */
		const val LAG = 1

		/** Cycles between the hold and setting X's cancelled route again. */
		const val RESET_AFTER_TICKS = 3L
	}
}
