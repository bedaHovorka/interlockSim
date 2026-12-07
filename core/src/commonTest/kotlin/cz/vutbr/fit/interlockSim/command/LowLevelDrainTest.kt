/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480): the control-step drain of the low-level queue.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import kotlin.test.Test

class LowLevelDrainTest {
	private val executed = mutableListOf<Pair<LowLevelCommand, Long>>()

	private val executor =
		LowLevelCommandExecutor { command, _, drainTick ->
			executed += command to drainTick
			CommitResult.Done
		}

	private fun admit(
		train: String,
		parentSeq: Long
	) = LowLevelCommand.AdmitTrain(train, ActionAuthor.LLM, parentSeq)

	@Test
	fun `every command of every queued batch is carried out in posting order at drain D`() {
		val queue = LowLevelCommandQueue()
		queue.post(LowLevelBatch(1L, 4L, 4L, listOf(admit("T1", 0L), admit("T2", 1L))))
		queue.post(LowLevelBatch(2L, 4L, 5L, listOf(admit("T3", 0L))))

		val commits = LowLevelDrain(queue, executor).drainAt(drainTick = 5L)

		assertThat(executed.map { it.first }).containsExactly(admit("T1", 0L), admit("T2", 1L), admit("T3", 0L))
		assertThat(executed.map { it.second }).containsExactly(5L, 5L, 5L)
		assertThat(commits.map { Triple(it.observedTick, it.snapshotTick, it.drainTick) })
			.containsExactly(Triple(4L, 4L, 5L), Triple(4L, 4L, 5L), Triple(4L, 5L, 5L))
		assertThat(commits.map { it.cycleId }).containsExactly(1L, 1L, 2L)
		assertThat(commits.map { it.result }).containsExactly(CommitResult.Done, CommitResult.Done, CommitResult.Done)
	}

	@Test
	fun `the commit callback sees each command right after it is carried out`() {
		val queue = LowLevelCommandQueue()
		queue.post(LowLevelBatch(1L, 3L, 3L, listOf(admit("T1", 0L), admit("T2", 1L))))
		val order = mutableListOf<String>()
		val drain =
			LowLevelDrain(
				queue,
				LowLevelCommandExecutor { command, _, _ ->
					order += "execute ${(command as LowLevelCommand.AdmitTrain).train}"
					CommitResult.Done
				}
			)

		drain.drainAt(3L) { order += "commit ${(it.command as LowLevelCommand.AdmitTrain).train}" }

		assertThat(order).containsExactly("execute T1", "commit T1", "execute T2", "commit T2")
	}

	@Test
	fun `a drain with nothing queued carries out nothing`() {
		assertThat(LowLevelDrain(LowLevelCommandQueue(), executor).drainAt(1L)).isEmpty()
		assertThat(executed).isEmpty()
	}

	@Test
	fun `the staleness bound is two control steps`() {
		assertThat(LowLevelDrain.STALENESS_BOUND_STEPS).isEqualTo(2)
	}
}
