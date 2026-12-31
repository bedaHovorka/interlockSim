/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480): the live switch conditions SetSwitch is refused on, read on a real station.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.admitting
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.Test

/**
 * [EnvironmentSwitchConditions] on the two-switch line: a free switch, a switch locked in a route, and the
 * occupied case of `SetSwitchRefusalsTest` (ADR part 2 §2.4: "A test pins case 2") — a switch whose
 * section a train stands on after its route lock was lifted is refused, and is not moved.
 */
class EnvironmentSwitchConditionsTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	private fun conditions() = EnvironmentSwitchConditions(simulationContext)

	@Test
	fun aFreeSwitchIsFreeAndAnUnknownOneUnknown() {
		assertThat(conditions().conditionOf("swY")).isEqualTo(SwitchCondition.FREE)
		assertThat(conditions().conditionOf("noSuchSwitch")).isEqualTo(SwitchCondition.UNKNOWN)
	}

	@Test
	fun aSwitchOfASetRouteIsLockedInTheRoute() {
		assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B")))

		assertThat(conditions().conditionOf("swY")).isEqualTo(SwitchCondition.LOCKED_IN_ROUTE)
	}

	@Test
	fun anOccupiedSwitchIsRefusedAndNotMoved() {
		assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B")))
		blockBetween("s3", "swY").enter(FakeTrackOccupant(TRAIN))
		val switch = findSwitchByName("swY")
		switch.unlock()
		val before = switch.conf
		val other = if (before == RailSwitch.Conf.MAIN) RailSwitch.Conf.BRANCH else RailSwitch.Conf.MAIN

		assertThat(conditions().conditionOf("swY")).isEqualTo(SwitchCondition.OCCUPIED)
		val result =
			NetworkCommandExecutor(DefaultNetworkActuatorPort(simulationContext, service), admitting(), null, conditions())
				.execute(LowLevelCommand.SetSwitch("swY", other, ActionAuthor.OPERATOR, 0L), 1L, 1L)

		assertThat((result as CommitResult.Refused).denial.code).isEqualTo(DenialCode.CONFLICT)
		assertThat(switch.conf).isEqualTo(before)
	}

	private companion object {
		const val TRAIN = "train1"
	}
}
