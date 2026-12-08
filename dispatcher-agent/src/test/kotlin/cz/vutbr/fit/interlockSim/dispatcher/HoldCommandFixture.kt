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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import io.mockk.every
import io.mockk.mockk

/**
 * A give-way hold the translator lets through, for the applier tests of the low-level hold (Issue #1483): the
 * held train stands at `S1`; train `T3` runs on its route `R3` (`S3` -> `B`), so `B` lies ahead of it. The
 * translator turns [command] into the low-level `Hold(train, AfterTrainClears("T3", "B"))`, which the applier's
 * executor carries to `TrainLifecyclePort.hold`.
 *
 * The route table is a MockK stub (its constructor is internal to `:core`): it only names the InOuts `A` and
 * `B`, which is all the hold pre-checks read of it here.
 */
internal object HoldCommandFixture {
	const val FOR_TRAIN = "T3"
	const val CLEAR_OF = "B"

	/** The release the translator gives [command]. */
	val release: HoldRelease = HoldRelease.AfterTrainClears(FOR_TRAIN, CLEAR_OF)

	fun command(train: String): HighLevelCommand = HighLevelCommand.HoldTrain(train, FOR_TRAIN, CLEAR_OF)

	private fun perception(
		train: String,
		signalAhead: String,
		velocity: Double
	) = TrainPerceptionReading(
		trainId = train,
		signalAheadName = signalAhead,
		signalAheadAspect = null,
		distanceToSignalAheadMetres = 0.0,
		currentSpeedLimitMps = 0.0,
		velocity = velocity,
		acceleration = 0.0,
		totalDistance = 0.0,
		frontSectionName = "f-$train",
		destinationInOutName = CLEAR_OF,
		scheduledArrivalTime = 0.0,
		isDwelling = false
	)

	/** The snapshot with [heldTrain] at `S1` and `T3` on `R3`. */
	fun snapshot(heldTrain: String): DispatchLoopSnapshot =
		DispatchLoopSnapshot(
			queuedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList(),
			tick = 1L,
			snapshot =
				SimulationSnapshot(
					simTime = 2.0,
					semaphores = emptyList(),
					blocks = emptyList(),
					trainPositions = emptyList(),
					timetables = emptyList(),
					trainPerceptions = listOf(perception(heldTrain, "S1", 0.0), perception(FOR_TRAIN, CLEAR_OF, 5.0)),
					routes = listOf(RouteReading("R3", FOR_TRAIN, "S3", CLEAR_OF, listOf("y1"), entered = true))
				)
		)

	/** A fresh stub per call: a test class that clears every mock between its tests would empty a shared one. */
	fun routeTable(): RouteTable =
		mockk {
			every { routes } returns emptyMap()
			every { throughRoutes } returns mapOf(RoutePair("A", CLEAR_OF) to RouteLookup.NoRoute)
		}
}
