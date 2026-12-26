/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): shared setup of the per-case denial tests through NetworkActuatorPort.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult

/**
 * The per-case denial tests of Issue #1464 ask the real [DefaultNetworkActuatorPort] on a real fixture
 * (vyhybna.xml unless a test class loads another) and read the typed [Denial] off the port result.
 *
 * Topology (`vyhybna.xml`): InOuts `A` and `B`; semaphores `zA`, `doA1`, `doA2`, `doB2`, `doB1`, `zB`;
 * switches `vA` and `vB`. `zA`, `doB1` and `doB2` face A to B; `doA1`, `doA2` and `zB` face B to A. The
 * signals facing a train from `zA` are `doB1` and `doB2`.
 */
abstract class DenialThroughPortTestBase : PathReservationServiceTestBase() {
	/** The port over [reservations] (default: the context's own service) on the loaded context. */
	protected fun port(reservations: PathReservationService = service): NetworkActuatorPort =
		DefaultNetworkActuatorPort(simulationContext, reservations)

	/** The typed denial of a refused [result]; fails when [result] is not a refusal. */
	protected fun denialOf(result: RouteRequestResult): Denial =
		(result as? RouteRequestResult.Denied)?.denial ?: error("Expected a refusal, got $result")
}
