/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): cancel_route through the translator and the drain.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.admitting
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.Test

/**
 * ADR part 2 §2.4, the cancel and its chain, end to end: `cancel_route(R<n>)` is translated against the
 * snapshot into `ReleaseRoute`, posted, drained, and carried out by the per-route release of #1469
 * (`releaseRouteById`) on the two-switch line. train1 holds R1 = A→s1, R2 = s1→s3 and R3 = s3→B.
 *
 * - **chain only**: cancelling R2 frees R2 and R3 (the chain from R2) and keeps R1;
 * - **all or nothing**: a chain that cannot be cut is refused whole with `RELEASE_REFUSED` and nothing changes;
 * - **deferral without a gap**: a chain in the approach-lock window is kept whole, no route of it freed early;
 * - **the blocks of an entered route ahead of the train stay reserved**: an entered route is refused, at N
 *   (`TRAIN_ON_RESERVED_BLOCK`) or, when it was entered between N and D, at commit (`PRECONDITION_CHANGED`).
 */
class CancelRouteCascadeTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	private fun reserveThreeRoutes() {
		val a = inOutNamed("A")
		listOf(findSemaphoreByName("s1"), findSemaphoreByName("s3"), inOutNamed("B")).forEach { target ->
			assertReservationSuccess(service.reservePath(TRAIN, a, target))
		}
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
	}

	private fun enterR1() =
		registry
			.heldRoute(1L)!!
			.blocks
			.single()
			.enter(FakeTrackOccupant(TRAIN))

	/** The snapshot the command is planned on: the live routes as values; [enteredShown] as entered. */
	private fun snapshot(
		enteredShown: Set<Long> = emptySet(),
		activeTrain: Boolean = false
	): DispatchLoopSnapshot =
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
						if (activeTrain) {
							listOf(
								TranslatorFixtures.perception(TRAIN, "s1", velocity = 0.0)
							)
						} else {
							emptyList()
						},
					routes =
						registry.heldRoutes().map {
							RouteReading("R${it.id}", TRAIN, "from", "to", listOf("x"), entered = it.id in enteredShown)
						}
				)
		)

	private fun cancel(
		routeId: String,
		planning: DispatchLoopSnapshot = snapshot()
	): InlineCycle =
		InlineCommandPipeline(
			RouteTable.EMPTY,
			NetworkCommandExecutor(
				DefaultNetworkActuatorPort(
					simulationContext,
					service
				),
				admitting()
			)
		).run(planning, listOf(HighLevelCommand.CancelRoute(routeId)), ActionAuthor.LLM, cycleId = 1L)

	@Test
	fun cancellingARouteFreesItsChainAndKeepsTheRoutesBeforeIt() {
		reserveThreeRoutes()
		enterR1()
		findSemaphoreByName("s1").signal = Signal.STOP

		val release =
			(
				cancel(
					"R2",
					snapshot(enteredShown = setOf(1L))
				).commits.single().result as CommitResult.RouteReleased
			).release

		assertThat(release.chainRouteIds).containsExactly("R2", "R3")
		assertThat(release.refused).isNull()
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L)
	}

	@Test
	fun aChainThatCannotBeCutIsRefusedWholeAndNothingChanges() {
		assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s1")))
		val k4 = blockBetween("s3", "swY")
		registry.registerAtomic(TRAIN, listOf(k4))
		val id = registry.openRoute(TRAIN, findSemaphoreByName("s3"), inOutNamed("B"), listOf(k4))
		val before = registry.heldRoutes().map { it.id }

		val release = (cancel("R$id").commits.single().result as CommitResult.RouteReleased).release

		assertThat(release.refused).isNotNull()
		assertThat(release.refused!!.code).isEqualTo(DenialCode.RELEASE_REFUSED)
		assertThat(registry.heldRoutes().map { it.id }).isEqualTo(before)
	}

	@Test
	fun aChainInTheApproachLockWindowIsKeptWholeWithNoGap() {
		reserveThreeRoutes()
		enterR1()
		assertThat(findSemaphoreByName("s1").signal.isAllowing(), "s1 shows proceed").isTrue()

		val release =
			(
				cancel(
					"R2",
					snapshot(enteredShown = setOf(1L))
				).commits.single().result as CommitResult.RouteReleased
			).release

		assertThat(release.deferred, "the chain is kept").isTrue()
		assertThat(release.refused).isNull()
		assertThat(registry.heldRoutes().map { it.id }, name = "no route of the chain freed early")
			.containsExactly(1L, 2L, 3L)
	}

	@Test
	fun anEnteredRouteOfAnActiveTrainIsRefusedAtTranslation() {
		reserveThreeRoutes()
		enterR1()

		val cycle = cancel("R1", snapshot(enteredShown = setOf(1L), activeTrain = true))

		assertThat(cycle.commits).isEmpty()
		assertThat(
			cycle.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.TRAIN_ON_RESERVED_BLOCK)
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
	}

	@Test
	fun aRouteEnteredBetweenNAndDIsRefusedAtCommitAndItsBlocksStayReserved() {
		reserveThreeRoutes()
		val planning = snapshot()
		enterR1()

		val result = cancel("R1", planning).commits.single().result

		assertThat(result).isInstanceOf<CommitResult.Refused>()
		assertThat((result as CommitResult.Refused).denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
	}

	/** Issue #1588 (`cancel_route` row `NO_ROUTE_HELD` at N): an id no live route has translates to nothing. */
	@Test
	fun anUnknownRouteIdIsRefusedNoRouteHeldAtTranslation() {
		reserveThreeRoutes()

		val cycle = cancel("R9")

		assertThat(cycle.commits).isEmpty()
		assertThat(
			cycle.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.NO_ROUTE_HELD)
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
	}

	/**
	 * Issue #1588 (`cancel_route` row `NO_ROUTE_HELD` at commit): an id live at N and freed before D is refused
	 * `PRECONDITION_CHANGED` at commit, and nothing else changes.
	 */
	@Test
	fun aRouteFreedBetweenNAndDIsRefusedAtCommitAndNothingElseChanges() {
		reserveThreeRoutes()
		val planning = snapshot()
		cancel("R3", planning)

		val result = cancel("R3", planning).commits.single().result

		assertThat(result).isInstanceOf<CommitResult.Refused>()
		assertThat((result as CommitResult.Refused).denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L)
	}

	/**
	 * Issue #1588 (railway-civil-engineer, 2026-12-08): with the train in approach of the route's start signal, the
	 * signal goes to STOP at once and the approach-locked sections stay reserved: "signal at STOP, release
	 * deferred". The start signal shows STOP before any track section of the chain is free.
	 */
	@Test
	fun aCancelInApproachPutsTheStartSignalToStopBeforeAnySectionIsFree() {
		reserveThreeRoutes()
		enterR1()
		val start = findSemaphoreByName("s1")
		assertThat(start.signal.isAllowing(), "s1 shows proceed before the cancel").isTrue()

		val release =
			(cancel("R2", snapshot(enteredShown = setOf(1L))).commits.single().result as CommitResult.RouteReleased)
				.release

		assertThat(start.signal.isAllowing(), "s1 shows STOP after the cancel").isFalse()
		assertThat(release.deferred, "release deferred").isTrue()
		assertThat(registry.heldRoutes().map { it.id }, name = "no section of the chain free yet")
			.containsExactly(1L, 2L, 3L)
	}

	private companion object {
		const val TRAIN = "train1"
	}
}
