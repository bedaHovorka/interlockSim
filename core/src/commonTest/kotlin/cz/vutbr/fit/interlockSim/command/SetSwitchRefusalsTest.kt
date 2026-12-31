/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): the refusals of the single switch operation.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import kotlin.test.Test

/**
 * ADR part 2 §2.4: `SetSwitch` (*jednotlivé přestavení výhybky*, OPERATOR in MANUAL only) is refused with
 * `CONFLICT` (class WAIT, `conflictAt` = the switch) when the switch is locked in a route, occupied, or held as
 * flank protection, and moves nothing. A free switch is moved through the port; a `false` port answer to a free
 * move is its own refusal (the switch does not exist there or cannot change its configuration — the reader,
 * not the port, reports a lock). A `SetSwitch` without a wired reader is refused fail-closed: a move that
 * cannot be checked against the conditions is not made. The live reading of the three conditions on a real
 * station is pinned by `EnvironmentSwitchConditionsTest`.
 */
class SetSwitchRefusalsTest {
	private val moves = mutableListOf<String>()
	private var switchMoves = true
	private val port =
		object : NetworkActuatorPort {
			override fun requestRoute(
				trainName: String,
				fromEndpointName: String,
				toEndpointName: String,
				recheck: RouteRecheck?
			): RouteRequestResult = error("not called")

			override fun releaseRoute(trainName: String): Boolean = error("not called")

			override fun setSwitchPosition(
				switchName: String,
				position: RailSwitch.Conf
			): Boolean {
				moves += "$switchName -> $position"
				return switchMoves
			}

			override fun setSignalAspect(
				semaphoreName: String,
				signal: Signal,
				trainName: String?
			): Boolean = error("not called")
		}

	private fun setSwitch(condition: SwitchCondition): CommitResult =
		NetworkCommandExecutor(port, admitting(), null, switchConditions = { condition })
			.execute(LowLevelCommand.SetSwitch("v1", RailSwitch.Conf.BRANCH, ActionAuthor.OPERATOR, 0L), 1L, 1L)

	private fun setSwitchWithoutReader(): CommitResult =
		NetworkCommandExecutor(port, admitting(), null)
			.execute(LowLevelCommand.SetSwitch("v1", RailSwitch.Conf.BRANCH, ActionAuthor.OPERATOR, 0L), 1L, 1L)

	private fun assertContention(result: CommitResult) {
		assertThat(result).isInstanceOf<CommitResult.Refused>()
		val denial = (result as CommitResult.Refused).denial
		assertThat(denial).isInstanceOf<Denial.Contention>()
		assertThat(denial.code).isEqualTo(DenialCode.CONFLICT)
		assertThat(denial.conflictAt).isEqualTo(
			ConflictElement(ConflictKind.SWITCH, "v1", required = RailSwitch.Conf.BRANCH)
		)
	}

	private fun assertConflict(condition: SwitchCondition) {
		val result = setSwitch(condition)

		assertContention(result)
		assertThat(moves).isEmpty()
	}

	@Test
	fun `a switch locked in a route is refused CONFLICT`() = assertConflict(SwitchCondition.LOCKED_IN_ROUTE)

	@Test
	fun `an occupied switch is refused CONFLICT`() = assertConflict(SwitchCondition.OCCUPIED)

	@Test
	fun `a switch held as flank protection is refused CONFLICT`() = assertConflict(SwitchCondition.FLANK_PROTECTED)

	@Test
	fun `an unknown switch is refused UNRESOLVED_ENDPOINT`() {
		val result = setSwitch(SwitchCondition.UNKNOWN)

		assertThat((result as CommitResult.Refused).denial.code).isEqualTo(DenialCode.UNRESOLVED_ENDPOINT)
		assertThat(moves).isEmpty()
	}

	@Test
	fun `a free switch is moved through the port`() {
		assertThat(setSwitch(SwitchCondition.FREE)).isEqualTo(CommitResult.Done)
		assertThat(moves).containsExactly("v1 -> BRANCH")
	}

	@Test
	fun `a SetSwitch with no switch-condition reader is refused fail-closed`() {
		val result = setSwitchWithoutReader()

		assertContention(result)
		assertThat((result as CommitResult.Refused).denial.detail)
			.isEqualTo(
				"The state of switch 'v1' cannot be checked: no switch-condition reader is wired, so it was not moved"
			)
		assertThat(moves).isEmpty()
	}

	@Test
	fun `a free switch the actuator refuses is reported unknown or unchangeable and not locked`() {
		switchMoves = false
		val result = setSwitch(SwitchCondition.FREE)
		switchMoves = true

		assertContention(result)
		assertThat((result as CommitResult.Refused).denial.detail)
			.isEqualTo("Switch 'v1' does not exist or cannot change its configuration; it was not moved")
		assertThat(moves).containsExactly("v1 -> BRANCH")
	}
}
