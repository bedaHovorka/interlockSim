/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotInstanceOf
import assertk.assertions.isTrue
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.NetworkCommandExecutor
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteIds
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.testutil.admitting
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * A reroute whose cancellation approach locking deferred, through the real drain, executor and actuator port (Issue
 * #1664; the ruling's "reroute replacement granted when `set_route` is re-issued after completion").
 *
 * On `vyhybna.xml` train T stands on the block `A - zA` with the route `zA -> doB1` set ahead of it, `zA` at proceed,
 * so the route's first block is approach-locked. The reroute's pair -- `ReleaseRoute` of that route, then the
 * replacement `SetRoute zA -> doB2` gated on it (`afterReleaseOf`) -- is drained: the cancellation is deferred and
 * registered, and the kernel refuses the replacement on the approach-locked section (#1639). After the booking window
 * the kernel completes the cancel
 * by itself (the time release) under the reroute's author, and the dispatcher's re-issued `set_route zA -> doB2` is
 * then granted.
 */
class RerouteAfterDeferredCancelTest : PathReservationServiceTestBase() {
	@Test
	fun `a deferred reroute is completed by the kernel and the re-issued set_route is then granted`() {
		occupy(blockBetween("A", "zA"), TRAIN)
		assertReservationSuccess(service.reservePath(TRAIN, findSemaphoreByName("zA"), findSemaphoreByName("doB1")))
		assertThat(findSemaphoreByName("zA").signal.isAllowing(), "zA after the route").isTrue()
		val routeId = RouteIds.format(registry.heldRoutes().single().id)
		val queue = LowLevelCommandQueue()
		val drain = LowLevelDrain(queue, NetworkCommandExecutor(DefaultNetworkActuatorPort(simulationContext), admitting()))
		val atReroute = mutableListOf<CommandCommit>()
		val atReissue = mutableListOf<CommandCommit>()
		val noted = mutableListOf<Set<Long>>()

		runBlocking {
			Simulation
				.create {
					Process.activate(
						object : Process() {
							override suspend fun actions() {
								queue.post(
									LowLevelBatch(
										1L,
										1L,
										1L,
										listOf(
											LowLevelCommand.ReleaseRoute(routeId, ActionAuthor.LLM, 0L),
											setRoute(afterReleaseOf = routeId)
										)
									)
								)
								atReroute += drain.drainAt(1L)
								noted += (service as DefaultPathReservationService).deferredCancels.replacementsOf(TRAIN)
								hold(PAST_WINDOW)
								service.expireStaleReservations()
								queue.post(LowLevelBatch(2L, 2L, 2L, listOf(setRoute(afterReleaseOf = null))))
								atReissue += drain.drainAt(2L)
							}
						}
					)
				}.run(RUN_END)
		}

		val release = atReroute[0].result
		assertThat(release).isInstanceOf(CommitResult.RouteReleased::class)
		assertThat((release as CommitResult.RouteReleased).release.deferredBlockIds, "deferred").isNotEmpty()
		// Issue #1639: a deferred cancellation hands the replacement to the kernel, which refuses it on the section the
		// approach lock still holds (the strict free-section rule), so no grant voids the registered cancel.
		val replacement = atReroute[1].result
		assertThat(replacement, "the replacement").isInstanceOf(CommitResult.RouteRequested::class)
		assertThat((replacement as CommitResult.RouteRequested).result, "the replacement's verdict")
			.isNotInstanceOf(RouteRequestResult.Reserved::class)
		// The reach claim of the reroute ruling (2026-12-15): the deferral keeps the whole cancelled route, so the
		// replacement from the same origin is refused in the same drain -- here by the divergence screen (the held
		// PathInfo still describes the cancelled route) -- and no replacement is noted for the pending cancel.
		assertThat(replacement.result, "refused while the cancelled route is held")
			.isInstanceOf(RouteRequestResult.DivergesFromHeldRoute::class)
		assertThat(noted.single(), "no replacement noted").isEmpty()
		val done = service.completedDeferredCancels().single()
		assertThat(done.author, "the reroute's author").isEqualTo(ActionAuthor.LLM)
		assertThat(done.routeId).isEqualTo(RouteIds.parse(routeId))
		val reissued = atReissue.single().result
		assertThat(reissued, "the re-issued set_route").isInstanceOf(CommitResult.RouteRequested::class)
		assertThat((reissued as CommitResult.RouteRequested).result).isInstanceOf(RouteRequestResult.Reserved::class)
		assertThat(registry.heldRoutes().map { it.to }, "the new route only").containsExactly(findSemaphoreByName("doB2"))
	}

	private fun setRoute(afterReleaseOf: String?) =
		LowLevelCommand.SetRoute(TRAIN, "zA", "doB2", null, null, true, afterReleaseOf, ActionAuthor.LLM, 0L)

	private companion object {
		const val TRAIN = "T"
		const val PAST_WINDOW = 1.5
		const val RUN_END = 10.0
	}
}
