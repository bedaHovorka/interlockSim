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
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.events.BlockEvent
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * A give-way hold of [DefaultTrainLifecyclePort] whose latch comes from a live environment (Issue #1483): the
 * train X = `T3` passes the point P = `B` wholly between two control steps, so no control step ever sees X on a
 * block bounded by P, and only the block-entry event on the environment's block-event bus can set the latch.
 *
 * The blocks, the occupancy reads and the event subscription are [EnvHoldWorld]'s over the `A — Sem — B` network
 * of [TestTopologies.linearPathWithSemaphoreNetwork]. The held train `T1` and its hold signal `S1` are not on that
 * network, so only those two reads (is a train active, which signal holds it) and the signal writes are stubbed;
 * the far-side check at install reads the [TranslatorFixtures] snapshot, where `T3`'s route runs to `B`.
 */
@DisplayName("Issue #1483 — a give-way hold latches from the live block-entry event")
class TrainLifecyclePortLiveLatchTest : PathReservationServiceTestBase() {
	private val aspectWrites = mutableListOf<Pair<String, Signal>>()
	private lateinit var port: DefaultTrainLifecyclePort
	private lateinit var blocks: List<DynamicTrackBlock>

	override fun loadTestContext(): DefaultSimulationContext = TestTopologies.linearPathWithSemaphoreNetwork().context

	@BeforeEach
	fun createPort() {
		val envWorld = EnvHoldWorld(environment, { emptyList() }, DefaultNetworkActuatorPort(environment))
		val world =
			object : HoldWorld by envWorld {
				override fun isActive(train: String): Boolean = train == HELD_TRAIN || train == FOR_TRAIN

				override fun holdSignalOf(train: String): String? = HOLD_SIGNAL.takeIf { train == HELD_TRAIN }

				override fun aspectOf(signal: String): Signal = Signal.FREE

				override fun setAspect(
					signal: String,
					aspect: Signal,
					train: String
				): Boolean {
					aspectWrites += signal to aspect
					return true
				}

				override fun hasRouteAhead(train: String): Boolean = true

				override fun reclearForRoute(
					train: String,
					signal: String
				): Boolean = setAspect(signal, Signal.FREE, train)
			}
		port = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })

		val inOuts = simulationContext.getInOuts().toList()
		val a = inOuts.single { it.name == "A" }
		val b = inOuts.single { it.name == CLEAR_OF }
		blocks = assertReservationSuccess(service.reservePath(FOR_TRAIN, a, b)).reservedBlocks
		require(blocks.size >= 2) { "The test needs a route of at least two blocks" }
	}

	/** X runs its whole reserved route, A to B, firing each entry the way `Train.Front.separatorAction` does. */
	private fun runForTrainThroughToB(fireEntryEvents: Boolean) {
		val occupant = FakeTrackOccupant(FOR_TRAIN)
		blocks.forEachIndexed { index, block ->
			val entry = block.ends().first()
			block.enter(occupant)
			if (fireEntryEvents) environment.fireBlockEvent(BlockEvent.OccupancySet(block, occupant, entry, index + 1.0))
			block.leave(occupant)
		}
	}

	@Test
	fun `X passing P between two control steps ends the hold at the next step`() {
		assertThat(port.hold(HELD_TRAIN, HoldRelease.AfterTrainClears(FOR_TRAIN, CLEAR_OF)))
			.isEqualTo(HoldOutcome.Accepted)
		port.evaluateHolds()
		assertThat(port.isHeld(HELD_TRAIN), name = "held while X has not reached P").isTrue()

		runForTrainThroughToB(fireEntryEvents = true)
		port.evaluateHolds()

		assertThat(port.isHeld(HELD_TRAIN)).isFalse()
		assertThat(aspectWrites, name = "STOP at install, the route's aspect at the end")
			.isEqualTo(listOf(HOLD_SIGNAL to Signal.STOP, HOLD_SIGNAL to Signal.FREE))
	}

	@Test
	fun `without the block-entry event a pass between two control steps is not seen`() {
		port.hold(HELD_TRAIN, HoldRelease.AfterTrainClears(FOR_TRAIN, CLEAR_OF))

		runForTrainThroughToB(fireEntryEvents = false)
		port.evaluateHolds()

		assertThat(port.isHeld(HELD_TRAIN), name = "the latch comes only from the event channel").isTrue()
	}

	private companion object {
		const val HELD_TRAIN = "T1"
		const val HOLD_SIGNAL = "S1"
		const val FOR_TRAIN = "T3"
		const val CLEAR_OF = "B"
	}
}
