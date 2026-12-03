/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.containsExactly
import cz.vutbr.fit.interlockSim.dispatcher.agents.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.bareDenial
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * `repeat` (#1463 Q5, KTL 8; Issue #1464 PR-B): the count of consecutive identical refusals of one train, where
 * the identity is train + command + endpoints + code, for both stages, with `STALE_SNAPSHOT` left out.
 */
@DisplayName("RepeatCounter counts consecutive identical refusals per train (Issue #1464)")
class RepeatCounterTest {
	private val authored = AuthoredAction(ActionAuthor.LLM, "test", "RequestRoute", 1L)

	private fun commit(
		code: DenialCode,
		train: String = "T1",
		to: String = "S11"
	): ActionOutcome =
		ActionOutcome(
			ActionPhase.APPLIED_THEN_FAILED,
			code.bareDenial(),
			authored,
			ActionSubject("request_route", train, "S3", to)
		)

	private fun preCheck(code: DenialCode): ActionOutcome =
		ActionOutcome(
			ActionPhase.REJECTED_BY_VALIDATOR,
			code.bareDenial(),
			authored,
			ActionSubject("request_route", "T1", "S3", "S11")
		)

	private fun stale(): ActionOutcome =
		ActionOutcome(
			ActionPhase.APPLIED_THEN_FAILED,
			Denial.Stale(DenialCode.STALE_SNAPSHOT, "stale", n = 1L, d = 4L, k = 2),
			authored,
			ActionSubject("request_route", "T1", "S3", "S11")
		)

	@Test
	fun `identical commit refusals count up`() {
		val counter = RepeatCounter()

		val repeats = List(3) { counter.next(commit(DenialCode.ORIGIN_NOT_CONTIGUOUS)) }

		assertThat(repeats).containsExactly(1, 2, 3)
	}

	@Test
	fun `identical pre-check refusals count up`() {
		val counter = RepeatCounter()

		val repeats = List(2) { counter.next(preCheck(DenialCode.NO_FREE_PATH)) }

		assertThat(repeats).containsExactly(1, 2)
	}

	@Test
	fun `another code or target restarts the count, per train`() {
		val counter = RepeatCounter()

		val repeats =
			listOf(
				counter.next(commit(DenialCode.ORIGIN_NOT_CONTIGUOUS)),
				counter.next(commit(DenialCode.ORIGIN_NOT_CONTIGUOUS, train = "T2")),
				counter.next(commit(DenialCode.ORIGIN_NOT_CONTIGUOUS)),
				counter.next(commit(DenialCode.ALL_PATHS_BLOCKED)),
				counter.next(commit(DenialCode.ALL_PATHS_BLOCKED, to = "S12")),
				counter.next(commit(DenialCode.ORIGIN_NOT_CONTIGUOUS, train = "T2"))
			)

		assertThat(repeats).containsExactly(1, 1, 2, 1, 1, 2)
	}

	@Test
	fun `a stale snapshot has no repeat and leaves the chain alone`() {
		val counter = RepeatCounter()

		val repeats =
			listOf(
				counter.next(commit(DenialCode.ORIGIN_NOT_CONTIGUOUS)),
				counter.next(stale()),
				counter.next(commit(DenialCode.ORIGIN_NOT_CONTIGUOUS))
			)

		assertThat(repeats).containsExactly(1, 0, 2)
	}

	@Test
	fun `an outcome without a denial has no repeat`() {
		val counter = RepeatCounter()
		val applied = ActionOutcome(ActionPhase.APPLIED, null, authored, ActionSubject("request_route", "T1", "S3", "S11"))

		assertThat(listOf(counter.next(applied))).containsExactly(0)
	}

	@Test
	fun `the composite sink stamps repeat onto what every delegate receives`() {
		val received = mutableListOf<Int>()
		val sink = CompositeActionOutcomeSink(ActionOutcomeSink { received += it.repeat })

		repeat(2) { sink.onActionOutcome(commit(DenialCode.CONFLICT)) }
		sink.onActionOutcome(stale())

		assertThat(received).containsExactly(1, 2, 0)
	}
}
