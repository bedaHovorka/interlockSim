/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.events.BlockEvent
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * [EnvHoldWorld] over a live simulation context (Issue #1483): the block reads and the occupancy subscription
 * that [DefaultTrainLifecyclePort] uses to end a give-way hold, on the `A — Sem — B` network of
 * [TestTopologies.linearPathWithSemaphoreNetwork].
 *
 * The train X = `T3` reserves the route `A → B` (a head block bounded by `A` and the semaphore, a tail block
 * bounded by the semaphore and `B`) and then enters the head block, so "occupies" and "holds" a block bounded by
 * a point differ: the tail is held (reserved) but not occupied.
 */
@DisplayName("Issue #1483 — EnvHoldWorld reads the live blocks and occupancy events")
class EnvHoldWorldTest : PathReservationServiceTestBase() {
	private lateinit var world: EnvHoldWorld
	private lateinit var head: DynamicTrackBlock

	override fun loadTestContext(): DefaultSimulationContext = TestTopologies.linearPathWithSemaphoreNetwork().context

	@BeforeEach
	fun createWorld() {
		world = EnvHoldWorld(environment, { emptyList() }, DefaultNetworkActuatorPort(environment))
	}

	/** Reserves `A → B` for [FOR_TRAIN] and keeps its head block (the one bounded by `A`). */
	private fun reserveForTrain() {
		val inOuts = simulationContext.getInOuts().toList()
		val a = inOuts.single { it.name == "A" }
		val b = inOuts.single { it.name == "B" }
		val blocks = assertReservationSuccess(service.reservePath(FOR_TRAIN, a, b)).reservedBlocks
		require(blocks.size >= 2) { "The test needs a route of at least two blocks" }
		head = blocks.first()
	}

	@Test
	fun `a reserved route is held but not occupied at either end`() {
		reserveForTrain()

		assertThat(world.holdsBlockBoundedBy(FOR_TRAIN, "A"), name = "holds at A").isTrue()
		assertThat(world.holdsBlockBoundedBy(FOR_TRAIN, "B"), name = "holds at B").isTrue()
		assertThat(world.occupiesBlockBoundedBy(FOR_TRAIN, "A"), name = "occupies at A").isFalse()
		assertThat(world.occupiesBlockBoundedBy(FOR_TRAIN, "B"), name = "occupies at B").isFalse()
		assertThat(world.hasRouteAhead(FOR_TRAIN), name = "route ahead").isTrue()
	}

	@Test
	fun `entering the head block occupies its ends only and keeps the reserved tail held`() {
		reserveForTrain()

		head.enter(FakeTrackOccupant(FOR_TRAIN))

		assertThat(world.occupiesBlockBoundedBy(FOR_TRAIN, "A"), name = "occupies at A").isTrue()
		assertThat(world.occupiesBlockBoundedBy(FOR_TRAIN, "B"), name = "occupies at B").isFalse()
		assertThat(world.holdsBlockBoundedBy(FOR_TRAIN, "B"), name = "holds at B").isTrue()
	}

	@Test
	fun `another train and an unknown point neither occupy nor hold anything`() {
		reserveForTrain()
		head.enter(FakeTrackOccupant(FOR_TRAIN))

		assertThat(world.occupiesBlockBoundedBy(HELD_TRAIN, "A")).isFalse()
		assertThat(world.holdsBlockBoundedBy(HELD_TRAIN, "B")).isFalse()
		assertThat(world.hasRouteAhead(HELD_TRAIN)).isFalse()
		assertThat(world.occupiesBlockBoundedBy(FOR_TRAIN, "NOWHERE")).isFalse()
		assertThat(world.holdsBlockBoundedBy(FOR_TRAIN, "NOWHERE")).isFalse()
	}

	@Test
	fun `watchOccupations reports a train's block entry with the occupant and the block's named ends`() {
		val occupations = mutableListOf<Pair<String, Set<String>>>()
		world.watchOccupations { train, boundaryNames -> occupations += train to boundaryNames }

		reserveForTrain()
		assertThat(occupations, name = "a reservation is not an occupation").isEmpty()

		// What `Train.Front.separatorAction` does on every block entry: enter the block, then fire OccupancySet
		// on the environment's block-event bus; on leaving, the block clears and OccupancyCleared follows.
		val occupant = FakeTrackOccupant(FOR_TRAIN)
		val entry = simulationContext.toDynamic(simulationContext.getInOuts().single { it.name == "A" })
		head.enter(occupant)
		environment.fireBlockEvent(BlockEvent.OccupancySet(head, occupant, entry, 2.0))
		head.leave(occupant)
		environment.fireBlockEvent(BlockEvent.OccupancyCleared(head, occupant, 4.0))

		assertThat(occupations, name = "only the entry is reported, not the release").single().given { (train, ends) ->
			assertThat(train).isEqualTo(FOR_TRAIN)
			assertThat(ends).contains("A")
			assertThat(ends).doesNotContain("B")
		}
	}

	@Test
	fun `simTime off a running simulation reads the zero fallback`() {
		assertThat(world.simTime()).isEqualTo(0.0)
	}

	@Test
	fun `no train is active when the loop has approved none`() {
		reserveForTrain()

		assertThat(world.isActive(FOR_TRAIN)).isFalse()
		assertThat(world.holdSignalOf(FOR_TRAIN), name = "no hold signal for an inactive train").isNull()
	}

	private companion object {
		/** The train X a give-way hold waits for. */
		const val FOR_TRAIN = "T3"

		/** The held train T, which owns nothing on this network. */
		const val HELD_TRAIN = "T1"
	}
}
