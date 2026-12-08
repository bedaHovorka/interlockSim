/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): a hold whose own set route conflicts is refused.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * ADR part 2 §2.3, `hold_train` row: a held train whose route is already set can lock what the other
 * train needs, a mutual block. So a hold is refused when a set route of `train` shares a section with a
 * live route of `for_train`, or with a route-table route of `for_train` that passes `clear_of`. The
 * code is `HOLD_CONFLICTS_WITH_ROUTE` (the pre-check code of #1464 for this row); the conflict names the
 * route and the alternative is to cancel it first.
 */
class HoldTrainConflictRefusedTest {
	private fun translate(
		routes: List<RouteReading>,
		command: HighLevelCommand
	): Translation =
		CommandTranslator.translate(
			TranslatorFixtures.snapshot(routes = routes),
			TranslatorFixtures.routeTable,
			listOf(command),
			ActionAuthor.LLM,
			cycleId = 1L
		)

	@Test
	fun `a set route of the held train over a section of the other train's live route refuses the hold`() {
		val heldTrainRoute = RouteReading("R5", "T1", "S1", "S3", listOf("y1"), entered = false)

		val translation =
			translate(
				listOf(TranslatorFixtures.r3, heldTrainRoute),
				HighLevelCommand.HoldTrain("T1", forTrain = "T3", clearOf = "B")
			)

		assertThat(translation.batch.commands).isEmpty()
		val denial = translation.refusals.single().denial
		assertThat(denial.code).isEqualTo(DenialCode.HOLD_CONFLICTS_WITH_ROUTE)
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ROUTE, "R5", holder = "T1"))
		assertThat(denial.alternatives).containsExactly("cancel_route R5")
	}

	@Test
	fun `a set route of the held train over a table route of the other train through clear_of refuses the hold`() {
		// T2 stands at S2; its route-table route S2 -> B passes B over section x1, which T1's route holds.
		val heldTrainRoute = RouteReading("R6", "T1", "S1", "S3", listOf("x1"), entered = false)

		val denial =
			translate(listOf(heldTrainRoute), HighLevelCommand.HoldTrain("T1", forTrain = "T2", clearOf = "B"))
				.refusals
				.single()
				.denial

		assertThat(denial.code).isEqualTo(DenialCode.HOLD_CONFLICTS_WITH_ROUTE)
	}

	@Test
	fun `a held train with no conflicting route is held`() {
		val translation =
			translate(
				listOf(TranslatorFixtures.r3),
				HighLevelCommand.HoldTrain("T1", forTrain = "T3", clearOf = "B")
			)

		assertThat(translation.refusals).isEmpty()
	}

	@Test
	fun `a hold whose clear_of names a switch is accepted like any point`() {
		// ADR part 2 §2.3: clear_of names a signal, switch or InOut. The switch v1 of the route table is a
		// known name; the conflict rule and the far-side rule (#1483), not the name gate, decide whether the
		// hold stands. T5 stands at S1, so v1 lies ahead of it on the S1 -> S2 routes, and T1 holds no route.
		val snapshot =
			TranslatorFixtures.snapshot(
				routes = emptyList(),
				perceptions =
					listOf(
						TranslatorFixtures.perception("T1", "S1"),
						TranslatorFixtures.perception("T5", "S1")
					)
			)

		val translation =
			CommandTranslator.translate(
				snapshot,
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.HoldTrain("T1", forTrain = "T5", clearOf = "v1")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).containsExactly(
			LowLevelCommand.Hold("T1", HoldRelease.AfterTrainClears("T5", "v1"), ActionAuthor.LLM, 0L)
		)
	}

	@Test
	fun `a table route of the other train through a switch clear_of refuses the hold`() {
		// T5 stands at S1, so its route-table routes from S1 that pass the switch v1 (the S1 -> S2 routes)
		// share b1 with T1's set route, and the conflict names it over clear_of = v1.
		val heldTrainRoute = RouteReading("R6", "T1", "S1", "S2", listOf("b1"), entered = false)
		val denyCommand = HighLevelCommand.HoldTrain("T1", forTrain = "T5", clearOf = "v1")
		val snapshot =
			TranslatorFixtures.snapshot(
				routes = listOf(heldTrainRoute),
				perceptions =
					listOf(
						TranslatorFixtures.perception("T1", "S1"),
						TranslatorFixtures.perception("T5", "S1")
					)
			)

		val denial =
			CommandTranslator
				.translate(snapshot, TranslatorFixtures.routeTable, listOf(denyCommand), ActionAuthor.LLM, 1L)
				.refusals
				.single()
				.denial

		assertThat(denial.code).isEqualTo(DenialCode.HOLD_CONFLICTS_WITH_ROUTE)
		assertThat(denial.detail).isEqualTo(
			"Train 'T1' holds route R6, which conflicts with the way of train 'T5' past v1; cancel the route first"
		)
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ROUTE, "R6", holder = "T1"))
		assertThat(denial.alternatives).containsExactly("cancel_route R6")
	}

	@Test
	fun `a hold for the train itself is refused BLANK_ARGUMENT and a hold of an unknown train UNKNOWN_TRAIN`() {
		assertThat(
			translate(emptyList(), HighLevelCommand.HoldTrain("T1", "T1", "S3"))
				.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.BLANK_ARGUMENT)
		assertThat(
			translate(emptyList(), HighLevelCommand.HoldTrain("T9", "T1", "S3"))
				.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.UNKNOWN_TRAIN)
		assertThat(
			translate(emptyList(), HighLevelCommand.HoldTrain("T4", "T1", "S3"))
				.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.TRAIN_NOT_ADMITTED)
	}
}
