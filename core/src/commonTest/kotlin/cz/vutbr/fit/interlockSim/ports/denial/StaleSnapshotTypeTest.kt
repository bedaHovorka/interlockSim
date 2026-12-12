/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): the type half of STALE_SNAPSHOT; #1480 raises it at the drain.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandExecutor
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import kotlin.test.Test

/**
 * [Denial.Stale] carries the snapshot tick N, the drain tick D and the bound K of a refused batch
 * (ADR part 1: refused when D - N > K). The type only accepts a refusal that its own numbers justify.
 *
 * The raise half (#1480): [LowLevelDrain] refuses a batch whose D - N exceeds K = 2 control steps with one
 * `STALE_SNAPSHOT` event per low-level command of the batch and carries out none of them; at D - N = 2 the
 * batch commits.
 */
class StaleSnapshotTypeTest {
	@Test
	fun aStaleDenialCarriesNDAndK() {
		val denial = Denial.Stale(DenialCode.STALE_SNAPSHOT, "snapshot 3 ticks old", n = 10, d = 13, k = 2)

		assertThat(denial.n).isEqualTo(10L)
		assertThat(denial.d).isEqualTo(13L)
		assertThat(denial.k).isEqualTo(2)
		assertThat(denial.denialClass).isEqualTo(DenialClass.REPLAN)
		assertThat(denial.stage).isEqualTo(DenialStage.COMMIT)
		assertThat(denial.blockedBy, name = "blockedBy").isEqualTo(emptyList())
		assertThat(denial.conflictAt, name = "conflictAt").isEqualTo(null)
	}

	@Test
	fun aDrainWithinTheBoundIsNotStale() {
		assertFailure { Denial.Stale(DenialCode.STALE_SNAPSHOT, "d", n = 10, d = 12, k = 2) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun aNegativeBoundIsRejected() {
		assertFailure { Denial.Stale(DenialCode.STALE_SNAPSHOT, "d", n = 10, d = 20, k = -1) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun onlyTheStaleCodeIsAccepted() {
		assertFailure { Denial.Stale(DenialCode.PRECONDITION_CHANGED, "d", n = 10, d = 13, k = 2) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	// ── The raise half (#1480): the drain at D refuses a batch planned on N when D - N > K = 2 ──

	private val executed = mutableListOf<LowLevelCommand>()
	private val executor =
		LowLevelCommandExecutor { command, _, _ ->
			executed += command
			CommitResult.Done
		}

	private fun batch(snapshotTick: Long) =
		LowLevelBatch(
			cycleId = 7L,
			observedTick = snapshotTick,
			snapshotTick = snapshotTick,
			commands =
				listOf(
					LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L),
					LowLevelCommand.ReleaseTrainRoutes("T2", ActionAuthor.LLM, 1L),
					LowLevelCommand.RequestTrainRoute("T3", "A", "S1", ActionAuthor.LLM, 2L)
				)
		)

	private fun drain(
		snapshotTick: Long,
		drainTick: Long
	): List<CommandCommit> {
		val queue = LowLevelCommandQueue()
		queue.post(batch(snapshotTick))
		return LowLevelDrain(queue, executor).drainAt(drainTick)
	}

	@Test
	fun aDrainTwoStepsAfterTheSnapshotCommitsTheBatch() {
		val commits = drain(snapshotTick = 10L, drainTick = 12L)

		assertThat(executed.size).isEqualTo(3)
		assertThat(commits.map { it.result }).containsExactly(CommitResult.Done, CommitResult.Done, CommitResult.Done)
	}

	@Test
	fun aDrainThreeStepsAfterTheSnapshotRefusesEveryCommandOfTheBatch() {
		val commits = drain(snapshotTick = 10L, drainTick = 13L)

		assertThat(executed, name = "nothing carried out").isEmpty()
		assertThat(commits.size, name = "one event per low-level command").isEqualTo(3)
		commits.forEach { commit ->
			val refused = commit.result
			assertThat(refused).isInstanceOf(CommitResult.Refused::class)
			val denial = (refused as CommitResult.Refused).denial
			assertThat(denial).isInstanceOf(Denial.Stale::class)
			denial as Denial.Stale
			assertThat(denial.code).isEqualTo(DenialCode.STALE_SNAPSHOT)
			assertThat(Triple(denial.n, denial.d, denial.k)).isEqualTo(Triple(10L, 13L, 2))
		}
		assertThat(commits.map { it.command.parentSeq }).containsExactly(0L, 1L, 2L)
	}

	@Test
	fun aStaleBatchDoesNotStopAFreshBatchOfTheSameDrain() {
		val queue = LowLevelCommandQueue()
		queue.post(batch(snapshotTick = 1L))
		queue.post(batch(snapshotTick = 13L))

		val commits = LowLevelDrain(queue, executor).drainAt(13L)

		assertThat(commits.map { it.result is CommitResult.Refused })
			.containsExactly(true, true, true, false, false, false)
		assertThat(executed.size).isEqualTo(3)
	}
}
