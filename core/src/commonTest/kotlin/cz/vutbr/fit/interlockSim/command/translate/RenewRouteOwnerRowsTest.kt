/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1589 row (a)): the owner rows of renew_route at N.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * `renew_route(route)` at N (ADR part 2 §2.3; traffic-simulation-expert ruling on #1589, 2026-12-12, option B): the
 * id must be live (`NO_ROUTE_HELD`, checked first), and its owner active (approved, started or not) or queued. An
 * owner that is neither is refused `TRAIN_ALREADY_EXITED` ("no longer in the run"): the snapshot cannot tell an
 * exited owner from a phantom one, and no route producer can give a route a phantom owner (#1459 O2), so
 * `UNKNOWN_TRAIN` is reserved and unreachable here. A refused renewal emits no low-level command, so it reaches no
 * port and changes no clock.
 *
 * The fixture: T1, T2 and T3 are approved (perceived; T1 stands at its start signal, not started), T4 is queued.
 */
class RenewRouteOwnerRowsTest {
	private val author = ActionAuthor.LLM

	private fun translate(
		routeId: String,
		routes: List<RouteReading>
	): Translation =
		CommandTranslator.translate(
			snapshot = TranslatorFixtures.snapshot(routes = routes),
			routeTable = TranslatorFixtures.routeTable,
			commands = listOf(HighLevelCommand.RenewRoute(routeId)),
			author = author,
			cycleId = 9L
		)

	private fun assertExitedRefusal(translation: Translation) {
		val denial = translation.refusals.single().denial
		assertThat(denial.code).isEqualTo(DenialCode.TRAIN_ALREADY_EXITED)
		assertThat(denial.detail).isEqualTo("Train 'T9' is no longer in the run")
		assertThat(translation.batch.commands, name = "no low-level command").isEmpty()
		assertThat(translation.emergency, name = "nothing on the emergency channel").isEmpty()
	}

	@Test
	fun `an entered route of an exited owner is refused TRAIN_ALREADY_EXITED and emits nothing`() {
		assertExitedRefusal(translate("R5", listOf(RouteReading("R5", "T9", "S3", "B", listOf("z1"), entered = true))))
	}

	@Test
	fun `a never-entered leftover route of an exited owner is refused TRAIN_ALREADY_EXITED too`() {
		assertExitedRefusal(translate("R6", listOf(RouteReading("R6", "T9", "S2", "B", listOf("z2"), entered = false))))
	}

	@Test
	fun `a route of an approved train that has not started is renewed`() {
		val translation = translate("R7", listOf(RouteReading("R7", "T1", "S1", "B", listOf("z3"), entered = false)))

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).containsExactly(LowLevelCommand.RenewRoute("R7", author, 0L))
	}

	@Test
	fun `a route of a queued train is renewed`() {
		val translation = translate("R8", listOf(RouteReading("R8", "T4", "A", "S1", listOf("z4"), entered = false)))

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).containsExactly(LowLevelCommand.RenewRoute("R8", author, 0L))
	}

	@Test
	fun `a dead id is refused NO_ROUTE_HELD before any owner row`() {
		val translation = translate("R5", listOf(RouteReading("R6", "T9", "S2", "B", listOf("z2"), entered = false)))

		assertThat(
			translation.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.NO_ROUTE_HELD)
		assertThat(translation.batch.commands).isEmpty()
	}
}
