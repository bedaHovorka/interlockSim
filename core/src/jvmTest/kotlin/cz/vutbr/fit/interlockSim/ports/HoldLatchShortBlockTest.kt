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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.context.DefaultEditingContext
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.sim.events.BlockEvent
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.toSimulationContext
import cz.vutbr.fit.interlockSim.util.Point
import org.junit.jupiter.api.Test

/**
 * `HoldLatchShortBlockTest` (command-model ADR part 2 §2.5; Issue #1484 row (a)): a 5 m block crossed between two
 * control steps still releases the hold. At line speed a train crosses 5 m in well under the 2.0 s control step, so
 * no control step ever sees it on the block; the latch must come from the block-entry event on the environment's
 * block-event bus.
 *
 * A pin of the #1483 behaviour, green on arrival: the latch already listens on that bus
 * (`EnvHoldWorld.watchOccupations`); `TrainLifecyclePortLiveLatchTest` pins the same on a longer route. Here the
 * point P = `B` bounds only the 5 m block `M — B`. The network: `A —200 m— M —5 m— B`. The held train `T1` and its
 * hold signal `S1` are not on it, so only those reads and the signal writes are stubbed; the far-side check at
 * install reads the [TranslatorFixtures] snapshot, where `T3`'s route runs to `B`.
 */
class HoldLatchShortBlockTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext {
		val editing = DefaultEditingContext(40, 20)
		val a = InOut("A", false, Cell.SpatialType.HORIZONTAL)
		val m = RailSemaphore("M", false, Cell.SpatialType.HORIZONTAL)
		val b = InOut(CLEAR_OF, true, Cell.SpatialType.HORIZONTAL)
		editing.putCell(Point(5, 10), a)
		editing.putCell(Point(20, 10), m)
		editing.putCell(Point(30, 10), b)
		editing.joinCells(Point(5, 10), Point(20, 10), SimpleTrackBlock(a, m, 200.0, 30.0))
		editing.joinCells(Point(20, 10), Point(30, 10), SimpleTrackBlock(m, b, SHORT_BLOCK_METRES, 30.0))
		return editing.use { toSimulationContext(it) }
	}

	@Test
	fun `a 5 m block crossed between two control steps releases the give-way hold`() {
		val envWorld = EnvHoldWorld(environment, { emptyList() }, DefaultNetworkActuatorPort(environment))
		val world =
			object : HoldWorld by envWorld {
				override fun isActive(train: String): Boolean = train == HELD_TRAIN || train == FOR_TRAIN

				override fun holdSignalOf(train: String): String? = HOLD_SIGNAL.takeIf { train == HELD_TRAIN }

				override fun aspectOf(signal: String): Signal = Signal.STOP

				override fun setAspect(
					signal: String,
					aspect: Signal,
					train: String
				): Boolean = true
			}
		val port = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })
		val blocks =
			assertReservationSuccess(
				service.reservePath(FOR_TRAIN, inOutNamed("A"), inOutNamed(CLEAR_OF))
			).reservedBlocks
		val shortBlock = blocks.last()
		assertThat(shortBlock.length(), name = "the block bounded by P").isEqualTo(SHORT_BLOCK_METRES)

		assertThat(port.hold(HELD_TRAIN, HoldRelease.AfterTrainClears(FOR_TRAIN, CLEAR_OF))).isEqualTo(HoldOutcome.Accepted)
		port.evaluateHolds()
		assertThat(port.isHeld(HELD_TRAIN), name = "held while X has not reached P").isTrue()

		// Between two control steps X enters the short block, fires its entry, and leaves the network.
		val occupant = FakeTrackOccupant(FOR_TRAIN)
		blocks.forEachIndexed { index, block ->
			block.enter(occupant)
			environment.fireBlockEvent(BlockEvent.OccupancySet(block, occupant, block.ends().first(), index + 1.0))
			block.leave(occupant)
		}
		port.evaluateHolds()

		assertThat(port.isHeld(HELD_TRAIN)).isFalse()
	}

	private companion object {
		const val HELD_TRAIN = "T1"
		const val HOLD_SIGNAL = "S1"
		const val FOR_TRAIN = "T3"
		const val CLEAR_OF = "B"
		const val SHORT_BLOCK_METRES = 5.0
	}
}
