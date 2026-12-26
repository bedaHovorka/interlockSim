/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): the two refusals the port decides before the kernel.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * An endpoint name that resolves to nothing is `UNRESOLVED_ENDPOINT` (NEVER) with `conflictAt` = the
 * endpoint; a train the main process does not know is `UNRESOLVED_TRAIN` (NEVER), the commit twin of the
 * pre-check `UNKNOWN_TRAIN`. Neither reaches the kernel.
 */
class UnresolvedEndpointAndUnknownTrainDenialTest : DenialThroughPortTestBase() {
	@Test
	fun anUnresolvedEndpointNamesTheEndpoint() {
		val result = port().requestRoute("T1", "zA", "NOWHERE")

		assertThat(result).isInstanceOf(RouteRequestResult.UnresolvedEndpoint::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.UNRESOLVED_ENDPOINT)
		assertThat(denial.denialClass).isEqualTo(DenialClass.NEVER)
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ENDPOINT, "NOWHERE"))
		assertThat(denial.detail).isEqualTo("Unknown route endpoint: NOWHERE")
	}

	@Test
	fun anUnknownTrainIsUnresolvedTrain() {
		// A main process that knows no train, approved or queued, over the real network (the context's
		// main process is set only by a run, so the context is a mock that delegates the lookups).
		val loop = mockk<ShuntingLoop>(relaxed = true)
		every { loop.getApprovedTrains() } returns emptyList()
		every { loop.latestDispatchLoopSnapshot() } returns
			DispatchLoopSnapshot(queuedTrains = emptyList(), innerBlockInputs = emptyList(), outerBlockInputs = emptyList())
		val context = mockk<DefaultSimulationContext>(relaxed = true)
		every { context.getInOuts() } returns simulationContext.getInOuts()
		every { context.getRailWayNetGrid() } returns simulationContext.getRailWayNetGrid()
		every { context.mainProcess } returns loop

		val result = DefaultNetworkActuatorPort(context, service).requestRoute("T9", "zA", "doB1")

		assertThat(result).isInstanceOf(RouteRequestResult.UnknownTrain::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.UNRESOLVED_TRAIN)
		assertThat(denial.stage).isEqualTo(DenialStage.COMMIT)
		assertThat(denial.denialClass).isEqualTo(DenialClass.NEVER)
		assertThat(denial.detail).isEqualTo("Unknown train 'T9': neither approved nor queued, nothing reserved")
	}
}
