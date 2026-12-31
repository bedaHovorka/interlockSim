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
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDrainFixture
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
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
 *
 * A `reroute` is a parent of two parts (Issue #1639 review): its `SetRoute` part is counted by the same rule when it
 * reached the kernel - granted, one block transition; refused by the port, one failed reservation - and a part not
 * carried out (its release refused) or a reroute the translator refused counts neither.
 *
 * The children of a multi-route `set_route` chain follow the same rule, one per child that reached the kernel: each
 * granted route counts a block transition, a refused one a failed reservation, a later child not carried out nothing.
 */
class V2SetRouteBookkeepingTest {
	private val actuator = mockk<NetworkActuatorPort>()
	private val transitions = mutableListOf<String>()
	private val failures = mutableListOf<Pair<String, RouteRequestResult>>()

	private fun applier(snapshot: () -> DispatchLoopSnapshot = { standingSnapshot() }): DispatchDecisionApplier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = actuator,
			onApproveTrain = admitting(),
			routeTable = routeTable(),
			snapshotSource = snapshot,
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

	private val routed = RoutedDrainFixture()

	/** Drains a routed reroute of T1 (release R1, then set A -> C) on [port]. */
	private fun rerouteRouted(port: NetworkActuatorPort) {
		val applier =
			routed.routedApplier(
				port,
				onFailedReservation = { train, result -> failures += train to result },
				onBlockTransition = { transitions += it }
			)
		val parent =
			RoutedDecision(
				HighLevelCommand.Reroute("T1", "C"),
				CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, "")
			)
		val setHalf =
			LowLevelCommand.SetRoute(
				train = "T1",
				fromName = "A",
				toName = "C",
				routeKey = "A-C",
				precondition = RoutePrecondition(1L, "A-C", "A", listOf("c1"), emptyList()),
				afterReleaseOf = "R1",
				author = ActionAuthor.LLM,
				parentSeq = 0L
			)
		routed.post(LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L) to parent, setHalf to parent)
		routed.drain(applier)
	}

	private fun rerouteActuator(
		release: RouteRelease,
		set: RouteRequestResult
	): NetworkActuatorPort =
		mockk(relaxed = true) {
			every { releaseRouteById("R1") } returns release
			every { requestRoute("T1", "A", "C", any()) } returns set
		}

	@Test
	fun `a granted reroute counts one block transition for its set part`() {
		rerouteRouted(rerouteActuator(RELEASED, RouteRequestResult.Reserved("T1", 1)))

		assertThat(transitions).containsExactly("T1")
		assertThat(failures).isEmpty()
	}

	@Test
	fun `a reroute whose set part the port refuses at D counts one failed reservation`() {
		val refused = RouteRequestResult.UnknownTrain("T1")

		rerouteRouted(rerouteActuator(RELEASED, refused))

		assertThat(failures).containsExactly("T1" to refused)
		assertThat(transitions).isEmpty()
	}

	@Test
	fun `a reroute whose set part is not carried out counts neither`() {
		val refusedRelease =
			RouteRelease(
				anyReleased = false,
				deferredBlockIds = listOf("a1"),
				refused = Denial.Plain(DenialCode.RELEASE_REFUSED, "cannot cut the route")
			)

		rerouteRouted(rerouteActuator(refusedRelease, RouteRequestResult.Reserved("T1", 1)))

		assertThat(transitions).isEmpty()
		assertThat(failures).isEmpty()
	}

	@Test
	fun `an inline reroute counts its granted set part once`() {
		val held = RouteReading("R1", "T1", "S2", "S3", listOf("z1"), entered = false)
		every { actuator.releaseRouteById("R1") } returns RELEASED
		every { actuator.requestRoute("T1", "S2", "S4", any<RouteRecheck>()) } returns
			RouteRequestResult.Reserved("T1", blocksCount = 1)

		applier { standingSnapshot(listOf(held)) }
			.applyCommands(listOf(HighLevelCommand.Reroute("T1", "S4")), ActionAuthor.LLM, "reroute pin", 1L)

		assertThat(transitions).containsExactly("T1")
		assertThat(failures).isEmpty()
	}

	@Test
	fun `a reroute the translator refuses counts neither`() {
		applier().applyCommands(listOf(HighLevelCommand.Reroute("T9", "S3")), ActionAuthor.LLM, "reroute pin", 1L)

		assertThat(transitions).isEmpty()
		assertThat(failures).isEmpty()
	}

	private fun chainChild(
		from: String,
		to: String,
		after: String?
	) = LowLevelCommand.SetRoute(
		train = "T1",
		fromName = from,
		toName = to,
		routeKey = "$from-$to",
		precondition = null,
		author = ActionAuthor.LLM,
		parentSeq = 0L,
		afterSetRouteOf = after
	)

	@Test
	fun `a routed set_route chain counts each child that reached the kernel and none not carried out`() {
		val refused = RouteRequestResult.UnknownTrain("T1")
		val port =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute("T1", "S1", "S2") } returns RouteRequestResult.Reserved("T1", 1)
				every { requestRoute("T1", "S2", "S5") } returns refused
			}
		val applier =
			routed.routedApplier(
				port,
				onFailedReservation = { train, result -> failures += train to result },
				onBlockTransition = { transitions += it }
			)
		val parent =
			RoutedDecision(
				HighLevelCommand.SetRoute("T1", "B"),
				CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, "")
			)
		routed.post(
			chainChild("S1", "S2", null) to parent,
			chainChild("S2", "S5", "S1-S2") to parent,
			chainChild("S5", "B", "S2-S5") to parent
		)

		routed.drain(applier)

		assertThat(transitions, name = "the granted first route").containsExactly("T1")
		assertThat(failures, name = "the refused second route; the third was not carried out").containsExactly(
			"T1" to refused
		)
	}

	@Test
	fun `an inline set_route chain counts each child that reached the kernel`() {
		val refused = RouteRequestResult.UnknownTrain("T1")
		every { actuator.requestRoute("T1", "S2", "S3", any<RouteRecheck>()) } returns RouteRequestResult.Reserved("T1", 1)
		every { actuator.requestRoute("T1", "S3", "S5", any<RouteRecheck>()) } returns refused
		// S5 is two routes ahead of T1 at S2: S2 -> S3, then S3 -> S5.
		applier().applyCommands(listOf(HighLevelCommand.SetRoute("T1", "S5")), ActionAuthor.LLM, "chain pin", 1L)

		assertThat(transitions, name = "the granted first route").containsExactly("T1")
		assertThat(failures, name = "the refused second route").containsExactly("T1" to refused)
	}

	/**
	 * A table stub answering from a real map, as [RerouteReplacementGatedTest] builds it: one route S2 -> S3, one
	 * S2 -> S4 for the inline reroute and one S3 -> S5 for the inline chain.
	 */
	private fun routeTable(): RouteTable =
		mockk {
			every { routes } returns
				mapOf(
					RoutePair("S2", "S3") to RouteLookup.Found(listOf(entry("S3", "z1"))),
					RoutePair("S2", "S4") to RouteLookup.Found(listOf(entry("S4", "w1"))),
					RoutePair("S3", "S5") to RouteLookup.Found(listOf(S3_TO_S5))
				)
			every { throughRoutes } returns emptyMap()
			every { lookup(any(), any()) } answers {
				routes[RoutePair(firstArg(), secondArg())]
			}
			every { entriesFrom(any()) } answers {
				routes.filterKeys { it.fromName == firstArg() }.values.flatMap { (it as RouteLookup.Found).routes }
			}
		}

	private fun entry(
		to: String,
		section: String
	) = RouteTableEntry("S2", to, "S2-$to", listOf(section), emptyList(), emptyList(), emptyList(), null)

	private companion object {
		/** The second route of the chain pin: from S3, where S2 -> S3 ends. */
		val S3_TO_S5 = RouteTableEntry("S3", "S5", "S3-S5", listOf("z2"), emptyList(), emptyList(), emptyList(), null)

		val RELEASED = RouteRelease(anyReleased = true, deferredBlockIds = emptyList())

		/** T1 stands at signal S2 and holds [routes] (none by default). */
		fun standingSnapshot(routes: List<RouteReading> = emptyList()): DispatchLoopSnapshot =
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
						routes = routes
					)
			)
	}
}
