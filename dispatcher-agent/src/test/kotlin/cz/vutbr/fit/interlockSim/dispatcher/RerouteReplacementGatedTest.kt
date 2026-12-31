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
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.ReleasedRouteState
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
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
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test

/**
 * ADR part 2 §2.3, the reroute row, at the agent stack's applier: the set half of a `reroute` is carried
 * out only when its cancellation went through at the drain (the drain gates the pair by
 * [cz.vutbr.fit.interlockSim.command.LowLevelCommand.SetRoute.afterReleaseOf], Issue #1480); a cancellation
 * deferred in the approach lock goes through, and the kernel judges the replacement (Issue #1639). When the
 * cancellation is refused, the replacement's outcome names both facts — the cancellation's
 * refusal *and* that the replacement was not carried out — so the agent is not told one
 * misleading denial for a command that in truth did not happen.
 */
class RerouteReplacementGatedTest {
	private val outcomes = mutableListOf<ActionOutcome>()
	private val actuator = mockk<NetworkActuatorPort>()

	private fun applier(): DispatchDecisionApplier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = actuator,
			onApproveTrain = admitting(),
			routeTable = routeTable(),
			snapshotSource = ::routedSnapshot,
			actionOutcomeSink = ActionOutcomeSink { outcomes += it }
		)

	private fun rerouteThrough() {
		applier().applyCommands(
			listOf(HighLevelCommand.Reroute("T1", "S3")),
			ActionAuthor.LLM,
			"reroute pin",
			tickIndex = 1L
		)
	}

	@Test
	fun `a refused cancellation leaves the replacement uncalled and tells both outcomes`() {
		every { actuator.releaseRouteById("R1") } returns
			RouteRelease(
				anyReleased = false,
				deferredBlockIds = emptyList(),
				refused = RefusedChain,
				routeState = ReleasedRouteState.LIVE
			)

		rerouteThrough()

		assertThat(outcomes.single().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		val denial = outcomes.single().denial!!
		assertThat(denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(denial.detail).isEqualTo(
			"replacement not carried out: " +
				"the cancellation of R1 was refused: RELEASE_REFUSED"
		)
		verify(exactly = 0) { actuator.requestRoute(any(), any(), any()) }
		verify(exactly = 0) { actuator.requestRoute(any(), any(), any(), any<RouteRecheck>()) }
	}

	@Test
	fun `a deferred cancellation hands the replacement to the kernel with the free-section rule`() {
		every { actuator.releaseRouteById("R1") } returns
			RouteRelease(anyReleased = false, deferredBlockIds = listOf("z1"), routeState = ReleasedRouteState.LIVE)
		// Issue #1664: the executor registers the deferred cancel for the kernel to complete.
		every { actuator.registerDeferredRouteCancel("R1", ActionAuthor.LLM) } just Runs
		val recheck = slot<RouteRecheck>()
		every { actuator.requestRoute("T1", "S1", "S3", capture(recheck)) } returns
			RouteRequestResult.Reserved("T1", blocksCount = 1)

		rerouteThrough()

		// Issue #1639: the approach lock put the start signal to STOP; the replacement is asked of the kernel, which
		// refuses it on a section the lock still holds (RouteRecheck.replacesRouteId).
		verify(exactly = 1) { actuator.requestRoute("T1", "S1", "S3", any<RouteRecheck>()) }
		assertThat(recheck.captured.replacesRouteId).isEqualTo("R1")
		assertThat(outcomes.single().phase).isEqualTo(ActionPhase.APPLIED)
		verify(exactly = 1) { actuator.registerDeferredRouteCancel("R1", ActionAuthor.LLM) }
	}

	@Test
	fun `a completed cancellation is followed by the replacement through the kernel`() {
		every { actuator.releaseRouteById("R1") } returns
			RouteRelease(anyReleased = true, deferredBlockIds = emptyList(), routeState = ReleasedRouteState.LIVE)
		every { actuator.requestRoute("T1", "S1", "S3", any<RouteRecheck>()) } returns
			RouteRequestResult.Reserved("T1", blocksCount = 2)

		rerouteThrough()

		assertThat(outcomes.single().phase).isEqualTo(ActionPhase.APPLIED)
		assertThat(outcomes.single().denial).isNull()
		verify(exactly = 1) { actuator.requestRoute("T1", "S1", "S3", any<RouteRecheck>()) }
	}

	/**
	 * A fresh table per test: a stub answering from a real map (the same pattern ActionValidatorTableTest
	 * uses, because the RouteTable constructor is internal to :core). A shared stub would not survive the
	 * test base's mock-clearing teardown, so [applier] builds one per test. The translator reads only
	 * [RouteTable.lookup], [RouteTable.routes] and [RouteTable.throughRoutes].
	 */
	private fun routeTable(): RouteTable =
		mockk {
			every { routes } returns
				mapOf(
					RoutePair("S1", "S3") to
						RouteLookup.Found(
							listOf(
								RouteTableEntry(
									"S1",
									"S3",
									"S1-S3",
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
		/** What the kernel answered the cancel of R1 with in the refused-cancellation pins. */
		val RefusedChain =
			Denial.Plain(DenialCode.RELEASE_REFUSED, "an untrimmable block keeps the chain whole")

		/** The planning snapshot the reroute translates against: T1 holds the live, unentered route R1. */
		fun routedSnapshot(): DispatchLoopSnapshot =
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
						routes = listOf(RouteReading("R1", "T1", "S1", "S2", listOf("x1"), entered = false))
					)
			)
	}
}
