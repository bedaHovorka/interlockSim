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
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.SemiAutoApprovalGateway
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * A typed denial in AUTO opens no dialog (Issue #1626, the first row of the "where each error shows" table): it shows
 * only in the run-record codes. On the decision path the one modal the GUI installs is the SEMI_AUTO approver of the
 * [SemiAutoApprovalGateway] (`SemiAutoApprovalDialog`); in AUTO a refused command never reaches it.
 */
@DisplayName("A denial in AUTO opens no dialog (Issue #1626)")
class AutoDenialOpensNoDialogTest {
	@Test
	fun `a refused route request in AUTO never calls the gateway's modal approver`() {
		val actuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { actuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.NoRouteExists(fromEndpointName = "zA", toEndpointName = "InOut-B")
		val approverCalls = AtomicInteger()
		val gateway =
			SemiAutoApprovalGateway().also {
				it.setApprover {
					approverCalls.incrementAndGet()
					true
				}
			}
		val queue = ActuatorCommandQueue()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = actuator,
				onApproveTrain = {},
				trainLifecyclePort = mockk<TrainLifecyclePort>(relaxed = true),
				modeState = DispatcherModeState().apply { setOverride(DispatcherMode.AUTO) },
				semiAutoApprover = gateway::approve,
				routeTable = RouteTable.EMPTY
			)
		queue.postAll(listOf(DispatchDecision.ReservePath("T1", "zA", "InOut-B")), ActionAuthor.LLM)

		applier.onControlStep()

		verify(exactly = 1) { actuator.requestRoute(any(), any(), any()) }
		assertThat(approverCalls.get(), name = "modal approver calls").isEqualTo(0)
		assertThat(gateway.isApprovalOpen(), name = "a dialog is open").isEqualTo(false)
	}
}
