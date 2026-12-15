/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1588, PR 1, owner ruling R44): the empty table plans no V2 command.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlin.test.Test

/**
 * Issue #1588 (PR 1, owner ruling R44), the command-level half of the rule-based arms' run-level check: on
 * [RouteTable.EMPTY] the translator plans no table-backed route. A `set_route` finds no table entry, so no
 * `routeKey` and no route precondition attaches and it is refused; the same holds for a `reroute` and a
 * `hold_train` probe (the empty table cannot supply what their rules read); the emergency channel stays empty
 * (nothing produces it before #1484). `cancel_route` and `renew_route` are different: they name a route by id
 * and read the SNAPSHOT's live routes (fixture train `T2` holds `R1`), so they pass through as today and the
 * drain re-checks them at D — the rule-based planner emits no such decision, which the whole-run pin covers
 * (the `:desktop-ui` test `RuleBasedArmEmitsOnlyV1DecisionKindsTest`). The key-less rule-based carriers still
 * pass their names through: [HighLevelCommand.ReservePath] keeps `routeKey == null` and `precondition == null`
 * (the V1 plain route, `countsBlockTransition`), [HighLevelCommand.ApproveTrain],
 * [HighLevelCommand.RequestRoute] and [HighLevelCommand.CancelTrainRoutes] translate as today. The wiring-level
 * half (the real arm reads this exact `RouteTable.EMPTY` instance in its translator and its hold port) is
 * `ArmRouteTableWiringTest`.
 */
class CommandTranslatorEmptyTableTest {
	/** The applier's translate call on this file's table: the empty one, for one cycle of the LLM author. */
	private fun translate(vararg commands: HighLevelCommand) =
		CommandTranslator.translate(
			TranslatorFixtures.snapshot(),
			RouteTable.EMPTY,
			commands.toList(),
			ActionAuthor.LLM,
			cycleId = 1L
		)

	@Test
	fun `the table-backed route kinds are refused on the empty table`() {
		val translation =
			translate(
				HighLevelCommand.SetRoute("T1", "S2"),
				HighLevelCommand.SetRoute("T1", "S2", via = "S1-S2b"),
				HighLevelCommand.Reroute("T1", "B"),
				HighLevelCommand.HoldTrain("T1", "T2", "B"),
				HighLevelCommand.SetRoute("T4", "S1")
			)

		assertThat(translation.batch.commands, name = "routed batch").isEmpty()
		assertThat(translation.emergency, name = "emergency channel").isEmpty()
		assertThat(translation.refusals.size, name = "refused probes").isEqualTo(5)
	}

	@Test
	fun `cancel_route and renew_route name a live route and pass their names through`() {
		val translation = translate(HighLevelCommand.CancelRoute("R1"), HighLevelCommand.RenewRoute("R1"))

		assertThat(translation.refusals, name = "refusals").isEmpty()
		assertThat(translation.emergency, name = "emergency channel").isEmpty()
		assertThat(translation.batch.commands).containsExactly(
			LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, parentSeq = 0),
			LowLevelCommand.RenewRoute("R1", ActionAuthor.LLM, parentSeq = 1)
		)
	}

	@Test
	fun `the key-less rule-based carriers still translate on the empty table`() {
		val translation =
			translate(
				HighLevelCommand.ApproveTrain("T4"),
				HighLevelCommand.ReservePath("T1", "S1", "S2"),
				HighLevelCommand.RequestRoute("T2", "S2", "B"),
				HighLevelCommand.CancelTrainRoutes("T3")
			)

		assertThat(translation.refusals, name = "refusals of the carriers").isEmpty()
		val route =
			translation.batch.commands
				.filterIsInstance<LowLevelCommand.SetRoute>()
				.single()
		assertThat(route.fromName).isEqualTo("S1")
		assertThat(route.toName).isEqualTo("S2")
		assertThat(route.routeKey, name = "route key of the plain carrier").isNull()
		assertThat(route.precondition, name = "route precondition of the plain carrier").isNull()
		assertThat(route.countsBlockTransition).isEqualTo(true)
		assertThat(translation.batch.commands).containsExactly(
			LowLevelCommand.AdmitTrain("T4", ActionAuthor.LLM, parentSeq = 0),
			route,
			LowLevelCommand.RequestTrainRoute("T2", "S2", "B", ActionAuthor.LLM, parentSeq = 2),
			LowLevelCommand.ReleaseTrainRoutes("T3", ActionAuthor.LLM, parentSeq = 3)
		)
	}

	@Test
	fun `the tool-side pre-check refuses a set_route on the empty table`() {
		val refusal =
			CommandTranslator.preCheck(TranslatorFixtures.snapshot(), RouteTable.EMPTY, HighLevelCommand.SetRoute("T1", "S2"))

		assertThat(refusal, name = "pre-check refusal of set_route").isNotNull()
	}
}
