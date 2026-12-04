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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The route records of [PathReservationRegistry] (Issue #1469, ruling R1): one record per
 * [PathReservationRegistry.openRoute], ids from 1 in grant order, pruned only by the registry's own
 * block removers ([PathReservationRegistry.unregisterBlock], [PathReservationRegistry.unregister],
 * [PathReservationRegistry.clear]), and an `entered` flag that latches.
 *
 * Runs on fresh registries over the vyhybna blocks: no kDisco run.
 */
class PathReservationRegistryRouteTest : PathReservationServiceTestBase() {
	private lateinit var fresh: PathReservationRegistry
	private lateinit var kA: DynamicTrackBlock
	private lateinit var zAvA: DynamicTrackBlock
	private lateinit var kB: DynamicTrackBlock
	private lateinit var a: DynamicPathSeparator
	private lateinit var b: DynamicPathSeparator

	@BeforeEach
	fun setUpFreshRegistry() {
		fresh = PathReservationRegistry(simulationContext) { 0.0 }
		kA = blockBetween("A", "zA")
		zAvA = blockBetween("zA", "vA")
		kB = blockBetween("B", "zB")
		a = inOutNamed("A")
		b = inOutNamed("B")
	}

	/** Registers [blocks] for [trainId] (the blocks stay FREE, so they can be released) and opens a route. */
	private fun commit(
		registry: PathReservationRegistry,
		trainId: String,
		vararg blocks: DynamicTrackBlock
	): Long {
		registry.registerAtomic(trainId, blocks.toList())
		return registry.openRoute(trainId, a, b, blocks.toList())
	}

	/** The ruling's partition invariant: the routes of each train exactly cover its holding, disjointly. */
	private fun assertRoutesPartitionTheHolding(vararg trains: String) {
		val routes = fresh.heldRoutes()
		val all = routes.flatMap { it.blocks }
		assertThat(all.toSet().size, name = "no block in two routes").isEqualTo(all.size)
		for (train in trains) {
			assertThat(routes.filter { it.trainId == train }.flatMap { it.blocks }.toSet(), name = "routes of $train")
				.isEqualTo(fresh.getBlocks(train).toSet())
		}
	}

	@Test
	fun openRouteAssignsIncreasingIdsFromOne() {
		val first = commit(fresh, "t1", kA)
		val second = commit(fresh, "t2", kB)
		val third = commit(fresh, "t1", zAvA)

		assertThat(listOf(first, second, third)).containsExactly(1L, 2L, 3L)
		assertThat(fresh.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
		val route = checkNotNull(fresh.heldRoute(2L))
		assertThat(route).isEqualTo(HeldRoute(2L, "t2", a, b, listOf(kB), entered = false))
	}

	@Test
	fun countersArePerRegistryInstance() {
		val other = PathReservationRegistry(simulationContext) { 0.0 }
		commit(fresh, "t1", kA)
		commit(fresh, "t1", zAvA)

		assertThat(commit(other, "t1", kA)).isEqualTo(1L)
	}

	@Test
	fun unregisterBlockPrunesItsRouteAndAnEmptyRouteDies() {
		val id = commit(fresh, "t1", kA, zAvA)

		assertThat(fresh.unregisterBlock("t1", kA)).isTrue()
		assertThat(checkNotNull(fresh.heldRoute(id)).blocks).containsExactly(zAvA)
		assertRoutesPartitionTheHolding("t1")

		assertThat(fresh.unregisterBlock("t1", zAvA)).isTrue()
		assertThat(fresh.heldRoute(id)).isNull()
		assertThat(fresh.heldRoutes()).isEmpty()
	}

	@Test
	fun aRefusedUnregisterBlockKeepsTheRoute() {
		val id = commit(fresh, "t1", kA)

		assertThat(fresh.unregisterBlock("t2", kA)).isFalse()
		assertThat(checkNotNull(fresh.heldRoute(id)).blocks).containsExactly(kA)
	}

	@Test
	fun unregisterTrainDeletesAllItsRoutes() {
		commit(fresh, "t1", kA)
		commit(fresh, "t1", zAvA)
		val other = commit(fresh, "t2", kB)

		fresh.unregister("t1")

		assertThat(fresh.heldRoutes().map { it.id }).containsExactly(other)
		assertRoutesPartitionTheHolding("t1", "t2")
	}

	@Test
	fun clearDeletesRoutesButKeepsTheCounter() {
		commit(fresh, "t1", kA)
		commit(fresh, "t2", kB)

		fresh.clear()

		assertThat(fresh.heldRoutes()).isEmpty()
		assertThat(commit(fresh, "t1", kA)).isEqualTo(3L)
	}

	@Test
	fun withdrawRouteRequiresTheNewestUntouchedId() {
		val older = commit(fresh, "t1", kA)
		val newest = commit(fresh, "t1", zAvA, kB)

		assertFailure { fresh.withdrawRoute(older) }.isInstanceOf<IllegalStateException>()

		fresh.unregisterBlock("t1", kB)
		assertFailure { fresh.withdrawRoute(newest) }.isInstanceOf<IllegalStateException>()
		assertThat(fresh.heldRoute(newest)).isNotNull()
	}

	@Test
	fun withdrawRouteFreesTheIdForTheNextCommit() {
		commit(fresh, "t1", kA)
		val withdrawn = commit(fresh, "t1", zAvA)

		fresh.withdrawRoute(withdrawn)

		assertThat(fresh.heldRoute(withdrawn)).isNull()
		// The withdraw leaves the blocks to the caller's rollback; the route record alone is gone.
		fresh.unregisterBlock("t1", zAvA)
		assertThat(commit(fresh, "t2", kB)).isEqualTo(withdrawn)
	}

	@Test
	fun routeSetsPartitionTheHolding() {
		commit(fresh, "t1", kA)
		assertRoutesPartitionTheHolding("t1")
		commit(fresh, "t1", zAvA)
		assertRoutesPartitionTheHolding("t1")
		commit(fresh, "t2", kB)
		assertRoutesPartitionTheHolding("t1", "t2")
		fresh.unregisterBlock("t1", kA)
		assertRoutesPartitionTheHolding("t1", "t2")
		fresh.unregister("t2")
		assertRoutesPartitionTheHolding("t1", "t2")
		fresh.clear()
		assertRoutesPartitionTheHolding("t1", "t2")
	}

	@Test
	fun openRouteRejectsABlockAlreadyInARoute() {
		commit(fresh, "t1", kA)

		assertFailure { fresh.openRoute("t1", a, b, listOf(kA)) }.isInstanceOf<IllegalStateException>()
		assertFailure { fresh.openRoute("t1", a, b, listOf(kB)) }.isInstanceOf<IllegalStateException>()
		assertThat(fresh.heldRoutes().map { it.id }).containsExactly(1L)
	}

	@Test
	fun enteredLatchesOnOccupancyAndNeverResets() {
		kA.setUpPath(kA.ends().first() as DynamicPathSeparator, "t1")
		zAvA.setUpPath(zAvA.ends().first() as DynamicPathSeparator, "t1")
		fresh.registerAtomic("t1", listOf(kA, zAvA))
		val id = fresh.openRoute("t1", a, b, listOf(kA, zAvA))
		assertThat(checkNotNull(fresh.heldRoute(id)).entered).isFalse()

		val occupant = FakeTrackOccupant("t1")
		kA.enter(occupant)
		assertThat(checkNotNull(fresh.heldRoute(id)).entered).isTrue()

		kA.leave(occupant)
		assertThat(fresh.heldRoutes().single().entered).isTrue()
		assertThat(fresh.heldRoutes().single().blocks).containsExactlyInAnyOrder(kA, zAvA)
	}
}
