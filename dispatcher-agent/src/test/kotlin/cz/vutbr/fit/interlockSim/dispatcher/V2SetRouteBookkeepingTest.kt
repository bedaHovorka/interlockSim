/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The run bookkeeping of a V2 `set_route` (review of #1588 PR 2): a reservation the port granted counts one block
 * transition and one it refused counts one failed reservation, exactly once each, as the V1 `ReservePath` and
 * `RequestRoute` paths count theirs. Before the fix a V2 run reported zero of both. The routed and the replay
 * paths carry the command out through the same [DispatchDecisionApplier] branch as [applyCommands] here.
 *
 * T1 stands at signal S2, so its `set_route` to S3 plans the elementary route S2 -> S3.
 */
class V2SetRouteBookkeepingTest {
	private val actuator = mockk<NetworkActuatorPort>()
	private val transitions = mutableListOf<String>()
	private val failures = mutableListOf<Pair<String, RouteRequestResult>>()

	private fun applier(): DispatchDecisionApplier =
		DispatchDecisionApplier(
			queue = ActuatorCommandQueue(),
			networkActuator = actuator,
			onApproveTrain = {},
			routeTable = routeTable(),
			snapshotSource = ::standingSnapshot,
			onBlockTransition = { transitions += it },
			onFailedReservation = { train, result -> failures += train to result }
		)

	private fun setRouteOf(train: String) {
		applier().applyCommands(
			listOf(HighLevelCommand.SetRoute(train, "S3")),
			ActionAuthor.LLM,
			"set_route pin",
			tickIndex = 1L
		)
	}

	@Test
	fun `a granted set_route counts one block transition and no failed reservation`() {
		every { actuator.requestRoute("T1", "S2", "S3", any<RouteRecheck>()) } returns
			RouteRequestResult.Reserved("T1", blocksCount = 2)

		setRouteOf("T1")

		assertThat(transitions).containsExactly("T1")
		assertThat(failures).isEmpty()
	}

	@Test
	fun `a refused set_route counts one failed reservation and no block transition`() {
		val refused = RouteRequestResult.UnknownTrain("T1")
		every { actuator.requestRoute("T1", "S2", "S3", any<RouteRecheck>()) } returns refused

		setRouteOf("T1")

		assertThat(failures).containsExactly("T1" to refused)
		assertThat(transitions).isEmpty()
	}

	@Test
	fun `a set_route the translator refuses counts neither`() {
		setRouteOf("T9")

		assertThat(transitions).isEmpty()
		assertThat(failures).isEmpty()
	}

	/** A table stub answering from a real map, as [RerouteReplacementGatedTest] builds it: one route S2 -> S3. */
	private fun routeTable(): RouteTable =
		mockk {
			every { routes } returns
				mapOf(
					RoutePair("S2", "S3") to
						RouteLookup.Found(
							listOf(
								RouteTableEntry(
									"S2",
									"S3",
									"S2-S3",
									listOf("z1"),
									emptyList(),
									emptyList(),
									emptyList(),
									null
								)
							)
						)
				)
			every { throughRoutes } returns emptyMap()
			every { lookup(any(), any()) } answers {
				routes[RoutePair(firstArg(), secondArg())]
			}
		}

	private companion object {
		/** T1 stands at signal S2 and holds no route. */
		fun standingSnapshot(): DispatchLoopSnapshot =
			DispatchLoopSnapshot(
				queuedTrains = emptyList(),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList(),
				tick = 3L,
				snapshot =
					SimulationSnapshot(
						simTime = 6.0,
						semaphores = emptyList(),
						blocks = emptyList(),
						trainPositions = emptyList(),
						timetables = emptyList(),
						trainPerceptions =
							listOf(
								TrainPerceptionReading(
									trainId = "T1",
									signalAheadName = "S2",
									signalAheadAspect = null,
									distanceToSignalAheadMetres = 0.0,
									currentSpeedLimitMps = 0.0,
									velocity = 0.0,
									acceleration = 0.0,
									totalDistance = 0.0,
									frontSectionName = "f-T1",
									destinationInOutName = "B",
									scheduledArrivalTime = 0.0,
									isDwelling = false
								)
							),
						routes = emptyList()
					)
			)
	}
}
