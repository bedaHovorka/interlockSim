/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480): the test-only lagged inline translator of ADR part 1 §6.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.LaggedInlinePipeline
import kotlin.test.Test

class LaggedInlinePipelineTest {
	private val executed = mutableListOf<Pair<LowLevelCommand, Long>>()
	private val executor =
		LowLevelCommandExecutor { command, _, drainTick ->
			executed += command to drainTick
			CommitResult.Done
		}

	/** Runs ticks 1..[ticks] with one approve_train at tick 1 and returns every commit. */
	private fun run(
		lag: Int,
		ticks: Long = 5L
	): List<CommandCommit> {
		val pipeline = LaggedInlinePipeline(lag, TranslatorFixtures.routeTable, executor)
		return (1L..ticks).flatMap { tick ->
			val commands = if (tick == 1L) listOf(HighLevelCommand.ApproveTrain("T4")) else emptyList()
			pipeline.step(TranslatorFixtures.snapshot(tick = tick), commands, ActionAuthor.LLM, cycleId = tick).commits
		}
	}

	@Test
	fun `with lag 0 the command is drained at its own tick`() {
		val commit = run(lag = 0).single()

		assertThat(Triple(commit.observedTick, commit.snapshotTick, commit.drainTick)).isEqualTo(Triple(1L, 1L, 1L))
	}

	@Test
	fun `with lag 2 the command is drained two steps after N and still commits`() {
		val commit = run(lag = 2).single()

		assertThat(commit.snapshotTick to commit.drainTick).isEqualTo(1L to 3L)
		assertThat(commit.result).isEqualTo(CommitResult.Done)
		assertThat(executed.map { it.second }).containsExactly(3L)
	}

	@Test
	fun `with lag 3 the command is refused STALE_SNAPSHOT and nothing is carried out`() {
		val commit = run(lag = 3).single()

		assertThat(commit.drainTick).isEqualTo(4L)
		assertThat((commit.result as CommitResult.Refused).denial.code).isEqualTo(DenialCode.STALE_SNAPSHOT)
		assertThat(executed).isEmpty()
	}

	@Test
	fun `a batch not yet due is not drained`() {
		assertThat(run(lag = 3, ticks = 3L)).isEmpty()
	}
}
