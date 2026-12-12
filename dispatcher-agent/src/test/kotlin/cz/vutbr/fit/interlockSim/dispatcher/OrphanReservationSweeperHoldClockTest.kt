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
import io.mockk.verify
import org.junit.jupiter.api.Test

/**
 * The third expiry clock, the orphan sweeper's holding clock (Issue #1484 row (a), ruling C1; command-model ADR part
 * 2 §2.5, RCE 1b; the kernel's two clocks are `HoldStopsExpiryClocksTest` in `:core`): while a hold is live on a
 * train ([ExpiryClocks.freeze]), its un-entered route and its un-travelled tail are not reclaimed, however long
 * they stand; at the end of the hold ([ExpiryClocks.thaw]) the clock restarts, so the reclaim comes a full
 * threshold after the end of the hold. The sweeper reads the clocks through its `expiryClocks` parameter.
 */
class OrphanReservationSweeperHoldClockTest {
	private val actuatorPort =
		mockk<NetworkActuatorPort>(relaxed = true).apply {
			every { releaseRouteDetailed(any()) } returns RouteRelease(true, emptyList())
		}
	private val partialReleaser =
		mockk<PartialRouteReleaser>().apply {
			every { releaseUntravelledTail(any(), any()) } returns TailRelease(listOf("k2"), false)
		}
	private val perceptionPort = mockk<NetworkPerceptionPort>()
	private val sensorPort = mockk<DispatchLoopSensorPort>().apply { every { getQueuedTrains() } returns emptyList() }
	private val clocks = ExpiryClocks()
	private val sweeper =
		OrphanReservationSweeper(
			perceptionPort = perceptionPort,
			dispatchLoopSensorPort = sensorPort,
			actuatorPort = actuatorPort,
			staleAfterSimSeconds = THRESHOLD,
			partialReleaser = partialReleaser,
			expiryClocks = clocks
		)

	private fun sweepAt(
		simTime: Double,
		blocks: List<BlockOccupancyReading>
	) {
		every { perceptionPort.snapshot() } returns
			SimulationSnapshot.EMPTY.copy(
				simTime = simTime,
				blocks = blocks,
				trainPositions = listOf(TrainPositionReading(TRAIN, 0.0, 0.0, 0.0, null))
			)
		sweeper.sweep()
	}

	private fun reading(
		blockId: String,
		state: TrackFacility.State
	) = BlockOccupancyReading(blockId = blockId, state = state, trainId = TRAIN)

	/** Sweeps every 2 s from 0 to [until], thawing the frozen train at [thawAt]. */
	private fun sweepHeldUntil(
		until: Double,
		thawAt: Double,
		blocks: List<BlockOccupancyReading>
	) {
		clocks.freeze(TRAIN)
		generateSequence(0.0) { it + 2.0 }.takeWhile { it <= until }.forEach { at ->
			if (at == thawAt) clocks.thaw(TRAIN, at)
			sweepAt(at, blocks)
		}
	}

	@Test
	fun `a held train's un-entered route is not reclaimed, and is a threshold after the hold ends`() {
		val route = listOf(reading("k1", TrackFacility.State.RESERVED), reading("k2", TrackFacility.State.RESERVED))

		sweepHeldUntil(until = THAW_AT + THRESHOLD - 2.0, thawAt = THAW_AT, blocks = route)
		verify(exactly = 0) { actuatorPort.releaseRouteDetailed(TRAIN) }

		sweepAt(THAW_AT + THRESHOLD, route)
		verify(exactly = 1) { actuatorPort.releaseRouteDetailed(TRAIN) }
	}

	@Test
	fun `a held train's un-travelled tail is not reclaimed, and is a threshold after the hold ends`() {
		val standing = listOf(reading("k1", TrackFacility.State.OCCUPIED), reading("k2", TrackFacility.State.RESERVED))

		sweepHeldUntil(until = THAW_AT + THRESHOLD - 2.0, thawAt = THAW_AT, blocks = standing)
		verify(exactly = 0) { partialReleaser.releaseUntravelledTail(TRAIN, any()) }

		sweepAt(THAW_AT + THRESHOLD, standing)
		verify(exactly = 1) { partialReleaser.releaseUntravelledTail(TRAIN, listOf("k2")) }
	}

	private companion object {
		const val TRAIN = "Train #1"
		const val THRESHOLD = 60.0

		/** Two thresholds into the hold: an unfrozen clock would have reclaimed the route long before. */
		const val THAW_AT = 2 * THRESHOLD + 4.0
	}
}
