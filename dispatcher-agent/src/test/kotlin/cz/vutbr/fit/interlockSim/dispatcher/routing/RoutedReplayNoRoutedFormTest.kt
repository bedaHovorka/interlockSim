/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayFailure
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Test

/**
 * A routed replay of a recording whose batch holds a command no decision maps to (a hold, Issue #1483, review
 * finding M3) stops with [ReplayFailure.NoRoutedForm]: [RoutedReplayFeeder] refuses it on the simulation thread
 * instead of throwing there, and posts nothing of the batch.
 *
 * The batch is stale (D − N = 5 > K), so the replay posts its recorded commands with their recorded parents and the
 * translator is not asked; `T1` is the first generated train of the run, admitted by nobody.
 */
class RoutedReplayNoRoutedFormTest : DispatcherKoinTestBase() {
	private val runs = RoutedReplayRuns(endTime = END_TIME)

	@Test
	fun `a recorded hold stops the routed replay with a NoRoutedForm failure`() {
		val hold = HighLevelCommand.HoldTrain("T1", forTrain = "T2", clearOf = "zB")
		val recording =
			CommandStreamRecording(
				header = runs.runningHeader(),
				requestedEndTime = END_TIME.toDouble(),
				trains = listOf("T1"),
				commands =
					listOf(
						RecordedCommand(
							seq = 0L,
							cycleId = 1L,
							observedTick = 1L,
							snapshotTick = 1L,
							drainTick = DRAIN_TICK,
							author = ActionAuthor.LLM,
							parentSeq = 0L,
							parent = hold,
							command = LowLevelCommand.Hold("T1", HoldRelease.AfterTrainClears("T2", "zB"), ActionAuthor.LLM, 0L),
							result = "STALE_SNAPSHOT"
						)
					),
				outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
			)

		val verdict = runs.replay(recording)

		assertThat(verdict).isInstanceOf(ReplayVerdict.Failed::class)
		val failure = (verdict as ReplayVerdict.Failed).failure
		assertThat(failure).isInstanceOf(ReplayFailure.NoRoutedForm::class)
		assertThat((failure as ReplayFailure.NoRoutedForm).drainTick).isEqualTo(DRAIN_TICK)
		assertThat(failure.message).isEqualTo(
			"Replay failed: cycle 1 drained at D=$DRAIN_TICK holds ${failure.command}, which has no decision form on " +
				"the routed path; a routed run cannot have recorded it"
		)
	}

	private companion object {
		const val END_TIME = 20L
		const val DRAIN_TICK = 6L
	}
}
