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
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.passAndRelease
import org.junit.jupiter.api.Test

/**
 * The condition of the whole-holding renewal (Issue #1589 row (a), railway-civil-engineer 2026-12-08): a train's
 * live routes always form ONE chain ahead of it, so a renewal of one of its routes, which restarts the clocks of the
 * owner's whole holding, never keeps a forgotten left-over route of the same train alive unseen.
 *
 * "One chain" is pinned as: in id (grant) order, each route starts where the one before it ends
 * (`next.from === previous.to`), the first starts at the train's origin or at the point the train has passed, and
 * no block of the train is outside a route. Checked after each kernel operation that adds or drops a route: commits,
 * a train passing a block, a chain release by id, a new commit after it, and the whole-holding expiry.
 *
 * The measure reads the record endpoints, and [RouteStore.onBlockReleased] retires a block but keeps its route's
 * `from`/`to`: after a partial tail expiry the endpoints can say more than the surviving blocks. Every scenario
 * below removes whole routes, so the measure holds here; re-express it over the surviving blocks before a
 * partial-expiry scenario relies on it (row (b) of #1589 or #1249).
 *
 * On the two-switch line (`A - k1 - s1 - k2 - swX - k3 - s3 - k4 - swY - k5 - s5 - k6 - B`).
 */
class TrainRoutesFormOneChainTest : ReservationExpiryTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	/** Asserts the one-chain rule for [TRAIN], its first route starting at [firstFrom]; returns the route ids. */
	private fun assertOneChain(firstFrom: DynamicPathSeparator): List<Long> {
		val routes = registry.heldRoutes().filter { it.trainId == TRAIN }.sortedBy { it.id }
		assertThat(routes.first().from, name = "the first route starts at the train").isSameInstanceAs(firstFrom)
		routes.zipWithNext().forEach { (previous, next) ->
			assertThat(next.from, name = "R${next.id} starts where R${previous.id} ends").isSameInstanceAs(previous.to)
		}
		assertThat(
			registry.getBlocks(TRAIN).all { block -> routes.any { block in it.blocks } },
			name = "every block of the train is in one of its routes"
		).isTrue()
		return routes.map { it.id }
	}

	@Test
	fun `the routes of three commits form one chain from the origin`() {
		val a = inOutNamed("A")
		listOf(findSemaphoreByName("s1"), findSemaphoreByName("s3"), inOutNamed("B")).forEach { target ->
			assertReservationSuccess(service.reservePath(TRAIN, a, target))
		}

		assertThat(assertOneChain(a)).containsExactly(1L, 2L, 3L)
	}

	@Test
	fun `a passed route leaves one chain from the point the train passed`() {
		val a = inOutNamed("A")
		listOf(findSemaphoreByName("s1"), findSemaphoreByName("s3"), inOutNamed("B")).forEach { target ->
			assertReservationSuccess(service.reservePath(TRAIN, a, target))
		}
		val k1 = checkNotNull(registry.heldRoute(1L)).blocks.single()

		service.passAndRelease(TRAIN, k1)

		assertThat(assertOneChain(findSemaphoreByName("s1"))).containsExactly(2L, 3L)
	}

	@Test
	fun `a chain release and a new commit after it keep one chain`() {
		val a = inOutNamed("A")
		listOf(findSemaphoreByName("s1"), findSemaphoreByName("s3"), inOutNamed("B")).forEach { target ->
			assertReservationSuccess(service.reservePath(TRAIN, a, target))
		}
		listOf("s1", "s3", "s5").forEach { findSemaphoreByName(it).signal = Signal.STOP }
		a.inSemaphore.signal = Signal.STOP

		service.releaseRouteChain(3L)
		assertThat(assertOneChain(a), name = "after the chain release").containsExactly(1L, 2L)

		assertReservationSuccess(service.reservePath(TRAIN, a, inOutNamed("B")))
		assertThat(assertOneChain(a), name = "after the new commit").containsExactly(1L, 2L, 4L)
	}

	@Test
	fun `the whole-holding expiry leaves no route behind`() {
		atSimTimes(
			0.0 to {
				val a = inOutNamed("A")
				listOf(findSemaphoreByName("s1"), inOutNamed("B")).forEach { target ->
					assertReservationSuccess(service.reservePath(TRAIN, a, target))
				}
				assertOneChain(a)
				listOf("s1", "s3", "s5").forEach { findSemaphoreByName(it).signal = Signal.STOP }
				a.inSemaphore.signal = Signal.STOP
			},
			PAST_TTL to { service.expireStaleReservations() }
		)

		assertThat(registry.heldRoutes()).isEmpty()
	}

	private companion object {
		const val TRAIN = "train1"
	}
}
