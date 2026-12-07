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
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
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

	/** Drains one batch of [ReleaseRoute, SetRoute(replacement)] where the executor answers the release [release]. */
	private fun drainReplacementAfter(
		release: CommitResult,
		afterReleaseOf: String? = "R1"
	): List<CommandCommit> {
		executed.clear()
		val queue = LowLevelCommandQueue()
		val commands =
			listOf(
				LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L),
				LowLevelCommand.SetRoute(
					"T1",
					"S1",
					"S2",
					"S1-S2a",
					null,
					false,
					afterReleaseOf,
					ActionAuthor.LLM,
					1L
				)
			)
		queue.post(LowLevelBatch(1L, 3L, 3L, commands))
		val drain =
			LowLevelDrain(
				queue,
				LowLevelCommandExecutor { command, _, drainTick ->
					executed += command to drainTick
					if (command is LowLevelCommand.ReleaseRoute) release else CommitResult.Done
				}
			)
		return drain.drainAt(3L)
	}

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

	@Test
	fun `a reroute replacement follows a completed cancellation to the executor`() {
		val commits =
			drainReplacementAfter(CommitResult.RouteReleased(RouteRelease(anyReleased = true, deferredBlockIds = emptyList())))

		assertThat(executed.map { it.first::class.simpleName }).containsExactly("ReleaseRoute", "SetRoute")
		assertThat((commits[1].command as LowLevelCommand.SetRoute).afterReleaseOf).isEqualTo("R1")
		assertThat(commits[1].result).isEqualTo(CommitResult.Done)
	}

	@Test
	fun `a reroute replacement is not carried out when its cancellation is refused at the drain`() {
		val commits =
			drainReplacementAfter(
				CommitResult.RouteReleased(
					RouteRelease(
						anyReleased = false,
						deferredBlockIds = emptyList(),
						refused = Denial.Plain(DenialCode.RELEASE_REFUSED, "an untrimmable block keeps the chain whole")
					)
				)
			)

		assertThat(executed.map { it.first::class.simpleName }).containsExactly("ReleaseRoute")
		val notCarried = commits[1].result as CommitResult.NotCarried
		assertThat(notCarried.denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(notCarried.denial.detail)
			.isEqualTo(
				"The replacement route for train 'T1' was not carried out: " +
					"the cancellation of R1 was refused: RELEASE_REFUSED"
			)
	}

	@Test
	fun `a reroute replacement is not carried out when its cancellation is deferred`() {
		val commits =
			drainReplacementAfter(
				CommitResult.RouteReleased(RouteRelease(anyReleased = false, deferredBlockIds = listOf("a1")))
			)

		assertThat(executed.map { it.first::class.simpleName }).containsExactly("ReleaseRoute")
		val denial = (commits[1].result as CommitResult.NotCarried).denial
		assertThat(denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(denial.detail)
			.isEqualTo(
				"The replacement route for train 'T1' was not carried out: " +
					"the cancellation of R1 is deferred in the approach lock and nothing was freed"
			)
	}

	@Test
	fun `a reroute replacement is not carried out when its cancellation is refused because the route went`() {
		val commits =
			drainReplacementAfter(
				CommitResult.Refused(
					Denial.PreconditionChanged(
						DenialCode.PRECONDITION_CHANGED,
						"Route R1 is no longer live since the snapshot of tick 3; nothing changed",
						conflictAt = ConflictElement(ConflictKind.ROUTE, "R1"),
						n = 3L,
						d = 3L
					)
				)
			)

		assertThat(executed.map { it.first::class.simpleName }).containsExactly("ReleaseRoute")
		val notCarried = commits[1].result as CommitResult.NotCarried
		assertThat(notCarried.denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(notCarried.denial.detail)
			.isEqualTo(
				"The replacement route for train 'T1' was not carried out: " +
					"the cancellation of R1 was refused: PRECONDITION_CHANGED"
			)
	}

	@Test
	fun `a plain route request after a refused release is still carried out`() {
		val commits =
			drainReplacementAfter(
				CommitResult.RouteReleased(RouteRelease(anyReleased = false, deferredBlockIds = listOf("a1"))),
				afterReleaseOf = null
			)

		assertThat(executed.map { it.first::class.simpleName }).containsExactly("ReleaseRoute", "SetRoute")
		assertThat(commits[1].result).isEqualTo(CommitResult.Done)
	}
}
