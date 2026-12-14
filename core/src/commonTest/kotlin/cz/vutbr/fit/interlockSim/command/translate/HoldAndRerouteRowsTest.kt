/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * The PRE_CHECK rows of `hold_train` and `reroute` (Issue #1639; ADR part 2 §2.3), each at O (the V2 tool's pre-check,
 * [CommandTranslator.preCheck], stamped with the tick of the snapshot the cycle observed) and at N (the routing
 * thread's translation of the same command, stamped with its own snapshot tick). The rows of
 * `HOLD_CONFLICTS_WITH_ROUTE`, `TRAIN_NOT_ADMITTED`, `BLANK_ARGUMENT` and `CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN` are pinned
 * in `HoldTrainConflictRefusedTest` and `HoldClearOfNotAheadRefusedTest`. A refusal detail never repeats a call
 * argument (amendment of 2026-12-14): the outcome line echoes the call.
 *
 * Fixture trains ([TranslatorFixtures]): `T1` at `S1` with no route, `T2` holding `R1` (`S2 -> B`, not entered),
 * `T3` on `R3` (entered), `T4` queued.
 */
class HoldAndRerouteRowsTest {
	private fun assertRow(
		command: HighLevelCommand,
		code: DenialCode,
		detail: String
	) {
		val atO = CommandTranslator.preCheck(TranslatorFixtures.snapshot(tick = O), TranslatorFixtures.routeTable, command)
		assertThat(atO, name = "refusal at O").isNotNull()
		assertThat(atO!!.tick, name = "tick at O").isEqualTo(O)
		assertThat(atO.denial.code, name = "code at O").isEqualTo(code)
		assertThat(atO.denial.detail, name = "detail at O").isEqualTo(detail)
		val atN =
			CommandTranslator
				.translate(
					TranslatorFixtures.snapshot(tick = N),
					TranslatorFixtures.routeTable,
					listOf(command),
					ActionAuthor.LLM,
					cycleId = 1L,
					observedTick = O
				).refusals
				.single()
		assertThat(atN.tick, name = "tick at N").isEqualTo(N)
		assertThat(atN.denial.code, name = "code at N").isEqualTo(code)
		assertThat(atN.denial.detail, name = "detail at N").isEqualTo(detail)
	}

	@Test
	fun `hold_train of an unknown train is refused UNKNOWN_TRAIN`() =
		assertRow(HighLevelCommand.HoldTrain("T9", "T3", "B"), DenialCode.UNKNOWN_TRAIN, NOT_IN_RUN)

	@Test
	fun `hold_train for an unknown for_train is refused UNKNOWN_TRAIN naming for_train`() =
		assertRow(HighLevelCommand.HoldTrain("T1", "T9", "B"), DenialCode.UNKNOWN_TRAIN, "for_train: $NOT_IN_RUN")

	@Test
	fun `hold_train with an unknown clear_of is refused UNKNOWN_ENDPOINT`() =
		assertRow(
			HighLevelCommand.HoldTrain("T1", "T3", "Nowhere"),
			DenialCode.UNKNOWN_ENDPOINT,
			"clear_of names no signal or track"
		)

	@Test
	fun `reroute of an unknown train is refused UNKNOWN_TRAIN`() =
		assertRow(HighLevelCommand.Reroute("T9", "S2"), DenialCode.UNKNOWN_TRAIN, NOT_IN_RUN)

	@Test
	fun `reroute of a train with no route is refused NO_ROUTE_HELD`() =
		assertRow(HighLevelCommand.Reroute("T1", "S2"), DenialCode.NO_ROUTE_HELD, "holds no route to reroute")

	@Test
	fun `reroute of a train on its entered route is refused TRAIN_ON_RESERVED_BLOCK`() =
		assertRow(
			HighLevelCommand.Reroute("T3", "S2"),
			DenialCode.TRAIN_ON_RESERVED_BLOCK,
			"has entered every route it holds"
		)

	@Test
	fun `reroute to the target its route already has is refused ROUTE_ALREADY_HELD_TO_SAME_TARGET`() =
		assertRow(
			HighLevelCommand.Reroute("T2", "B"),
			DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET,
			"its held route already ends there"
		)

	private companion object {
		const val O = 4L
		const val N = 6L
	}
}
