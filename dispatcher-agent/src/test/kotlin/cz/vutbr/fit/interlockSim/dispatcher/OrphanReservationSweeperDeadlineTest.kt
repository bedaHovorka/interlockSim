/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryClocks
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.BlockOccupancyReading
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The orphan sweeper's deadline of an owner's holding (Issue #1249, agent-architect ruling D3): the simulated second
 * at which the sweeper's C4 or C5 clock reaches its threshold, the second it acts at when nothing else happens. The
 * YOUR ROUTES block shows the minimum of this and the kernel's deadline, because for a train creeping inside one block
 * C5 runs while the kernel's C2 keeps restarting.
 *
 * The value is the one the last [OrphanReservationSweeper.sweep] left: `null` for an owner the sweeper tracks no
 * holding of, for a frozen owner (a live hold) and for a standing train when no partial releaser is wired. Reading it
 * changes no clock.
 */
class OrphanReservationSweeperDeadlineTest {
	private val actuatorPort =
		mockk<NetworkActuatorPort>(relaxed = true).apply {
			every { releaseRouteDetailed(any()) } returns RouteRelease(true, emptyList())
		}

	private val clocks = ExpiryClocks()

	private val perceptionPort = mockk<NetworkPerceptionPort>()

	private val sensorPort = mockk<DispatchLoopSensorPort>().apply { every { getQueuedTrains() } returns emptyList() }

	private fun sweeper(partialReleaser: PartialRouteReleaser? = PartialRouteReleaser { _, ids -> TailRelease(ids) }) =
		OrphanReservationSweeper(
			perceptionPort = perceptionPort,
			dispatchLoopSensorPort = sensorPort,
			actuatorPort = actuatorPort,
			staleAfterSimSeconds = THRESHOLD,
			partialReleaser = partialReleaser,
			expiryClocks = clocks
		)

	/** One sweep at [simTime] with [blocks] held and [TRAIN] active, moving at [velocity]. */
	private fun OrphanReservationSweeper.sweepAt(
		simTime: Double,
		blocks: List<BlockOccupancyReading>,
		velocity: Double = 0.0
	) {
		every { perceptionPort.snapshot() } returns
			SimulationSnapshot.EMPTY.copy(
				simTime = simTime,
				blocks = blocks,
				trainPositions = listOf(TrainPositionReading(TRAIN, velocity, 0.0, simTime * velocity, null))
			)
		sweep()
	}

	private val unTravelled =
		listOf(
			BlockOccupancyReading("k1", TrackFacility.State.RESERVED, TRAIN),
			BlockOccupancyReading("k2", TrackFacility.State.RESERVED, TRAIN)
		)

	/** The train stands (or creeps) on k1 and holds k2 un-travelled ahead. */
	private val tailAhead =
		listOf(
			BlockOccupancyReading("k1", TrackFacility.State.OCCUPIED, TRAIN),
			BlockOccupancyReading("k2", TrackFacility.State.RESERVED, TRAIN)
		)

	@Test
	fun `C4 an un-travelled holding expires a threshold after the sweeper first saw it`() {
		val sweeper = sweeper()
		sweeper.sweepAt(10.0, unTravelled)
		sweeper.sweepAt(12.0, unTravelled)

		assertThat(sweeper.deadlineOf(TRAIN)).isEqualTo(10.0 + THRESHOLD)
	}

	@Test
	fun `C5 a creeping train with an unchanged tail expires a threshold after first sight`() {
		val sweeper = sweeper()
		// The train moves inside k1 (the kernel's C2 clock restarts on that), but its tail stays k2.
		sweeper.sweepAt(10.0, tailAhead, velocity = 0.5)
		sweeper.sweepAt(12.0, tailAhead, velocity = 0.5)
		sweeper.sweepAt(14.0, tailAhead, velocity = 0.5)

		assertThat(sweeper.deadlineOf(TRAIN)).isEqualTo(10.0 + THRESHOLD)
	}

	@Test
	fun `a frozen owner has no deadline`() {
		val sweeper = sweeper()
		clocks.freeze(TRAIN)
		sweeper.sweepAt(10.0, unTravelled)
		sweeper.sweepAt(12.0, unTravelled)

		assertThat(sweeper.deadlineOf(TRAIN)).isNull()
	}

	@Test
	fun `after a renewal the deadline counts from the clock floor`() {
		val sweeper = sweeper()
		sweeper.sweepAt(10.0, unTravelled)
		clocks.restart(TRAIN, 30.0)
		sweeper.sweepAt(32.0, unTravelled)

		assertThat(sweeper.deadlineOf(TRAIN)).isEqualTo(30.0 + THRESHOLD)
	}

	@Test
	fun `a standing train has no deadline when no partial releaser is wired`() {
		val sweeper = sweeper(partialReleaser = null)
		sweeper.sweepAt(10.0, tailAhead)
		sweeper.sweepAt(12.0, tailAhead)

		assertThat(sweeper.deadlineOf(TRAIN)).isNull()
	}

	@Test
	fun `an owner the sweeper tracks no holding of has no deadline`() {
		val sweeper = sweeper()
		sweeper.sweepAt(10.0, unTravelled)

		assertThat(sweeper.deadlineOf("Train #9")).isNull()
	}

	@Test
	fun `reading the deadline changes no clock`() {
		val read = sweeper()
		val unread = sweeper()
		listOf(read, unread).forEach { it.sweepAt(10.0, unTravelled) }
		repeat(3) { read.deadlineOf(TRAIN) }
		listOf(read, unread).forEach { it.sweepAt(10.0 + THRESHOLD, unTravelled) }

		assertThat(read.staleReleaseCount, name = "acted on the deadline").isEqualTo(1)
		assertThat(read.staleReleaseCount).isEqualTo(unread.staleReleaseCount)
	}

	private companion object {
		const val TRAIN = "Train #1"
		const val THRESHOLD = 60.0
	}
}
