/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): the V1 cancel_route by train keeps today's by-train release.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.admitting
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.cellsOfType
import org.junit.jupiter.api.Test

/**
 * ADR part 2 §2.7: V1 `cancel_route(train)` is `CancelTrainRoutes`, translated into `ReleaseTrainRoutes`
 * and carried out by today's by-train `releaseRouteDetailed` (`RouteReleaser.releasePathDetailed`),
 * which also frees the un-travelled tail of an entered route (TSE 6). On two identical two-switch lines
 * (train1 holds A→s1, s1→s3, s3→B, stands on A→s1, and s1 is back at STOP), the command through the translator and the drain
 * answers and leaves the same state as today's direct port call.
 */
class V1CancelRouteByTrainTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	private fun prepare(
		context: DefaultSimulationContext,
		reservations: PathReservationService,
		heldRoutes: PathReservationRegistry
	) {
		val a = context.getInOuts().first { it.name == "A" }
		val semaphores = context.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>().associateBy { it.name }
		val b = context.getInOuts().first { it.name == "B" }
		listOf(semaphores.getValue("s1"), semaphores.getValue("s3"), b).forEach { target ->
			assertReservationSuccess(reservations.reservePath(TRAIN, a, target))
		}
		heldRoutes
			.heldRoute(1L)!!
			.blocks
			.single()
			.enter(FakeTrackOccupant(TRAIN))
		// Out of the approach-lock window, so the release is not deferred.
		semaphores.getValue("s1").signal = Signal.STOP
	}

	private fun PathReservationRegistry.heldBlockIds(): List<String> =
		heldRoutes().flatMap { route -> route.blocks.map { BlockIdentity.stableBlockId(it) } }

	@Test
	fun theTranslatedCancelReleasesExactlyWhatTodaysByTrainReleaseDoes() {
		prepare(simulationContext, service, registry)
		val commit =
			InlineCommandPipeline(
				RouteTable.EMPTY,
				NetworkCommandExecutor(
					DefaultNetworkActuatorPort(
						simulationContext,
						service
					),
					admitting()
				)
			).run(DispatchLoopSnapshot.EMPTY, listOf(HighLevelCommand.CancelTrainRoutes(TRAIN)), ActionAuthor.LLM, 1L)
				.commits
				.single()

		val todayContext =
			TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory).tracked()
		val todayRegistry = todayContext.scope.get<PathReservationRegistry>()
		val todayService = todayContext.getRoutingServices().getPathReservationService()
		prepare(todayContext, todayService, todayRegistry)
		val today: RouteRelease = DefaultNetworkActuatorPort(todayContext, todayService).releaseRouteDetailed(TRAIN)

		assertThat(commit.command).isEqualTo(LowLevelCommand.ReleaseTrainRoutes(TRAIN, ActionAuthor.LLM, 0L))
		assertThat((commit.result as CommitResult.RouteReleased).release).isEqualTo(today)
		assertThat(registry.heldBlockIds()).isEqualTo(todayRegistry.heldBlockIds())
		assertThat(registry.heldRoutes().map { it.id }, name = "the un-travelled tail is freed").containsExactly(1L)
	}

	private companion object {
		const val TRAIN = "train1"
	}
}
