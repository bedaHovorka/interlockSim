/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * A typed denial in AUTO opens no dialog (Issue #1626, the first row of the "where each error shows" table): it shows
 * only in the run-record codes. Since Issue #1619 no modal opens in any mode: SEMI_AUTO holds a non-modal row in the
 * [SemiAutoRowHolder]; in AUTO a refused command never becomes a row.
 */
@DisplayName("A denial in AUTO opens no dialog (Issue #1626)")
class AutoDenialOpensNoDialogTest {
	@Test
	fun `a refused route request in AUTO holds no SEMI_AUTO row`() {
		val actuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { actuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.NoRouteExists(fromEndpointName = "zA", toEndpointName = "InOut-B")
		val rows = SemiAutoRowHolder()
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = actuator,
				onApproveTrain = admitting(),
				trainLifecyclePort = mockk<TrainLifecyclePort>(relaxed = true),
				modeState = DispatcherModeState().apply { setOverride(DispatcherMode.AUTO) },
				semiAutoRows = rows,
				routeTable = RouteTable.EMPTY
			)
		queue.postAll(listOf(HighLevelCommand.ReservePath("T1", "zA", "InOut-B")), ActionAuthor.LLM)

		applier.onControlStep()

		verify(exactly = 1) { actuator.requestRoute(any(), any(), any()) }
		assertThat(rows.views().size, name = "SEMI_AUTO rows").isEqualTo(0)
	}
}
