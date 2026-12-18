/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Unit tests for [toDispatchObservation] (Issues #1343, #1354): the projection of one published tick-stamped record
 * into the observation a planning cycle consumes. Converted from the tests of the removed `LatestObservationReader`
 * (Issue #1413, kotlin-tech-lead Phase 4 F9), whose sensor-port read and EMPTY guard went with it.
 */
@DisplayName("toDispatchObservation projects one published tick-stamped record (#1343, #1354)")
class DispatchObservationProjectionTest {
	private val snapshot = SimulationSnapshot.EMPTY.copy(simTime = 42.0)

	private val input =
		BlockInputObservation(
			blockId = "kB",
			towardSemaphoreName = "zB",
			state = TrackFacility.State.OCCUPIED,
			ownerTrainId = "Train #4",
			isApproachingThisInput = true,
			pathSetUpTowardThisInput = false,
			pathAlreadyExtendedBeyond = false
		)

	private val record =
		DispatchLoopSnapshot(
			queuedTrains = listOf(QueuedTrainObservation("Train #5", "A", "B")),
			innerBlockInputs = listOf(input.copy(blockId = "k1", towardSemaphoreName = "doA1")),
			outerBlockInputs = listOf(input),
			tick = 7L,
			snapshot = snapshot
		)

	@Test
	@DisplayName("builds the whole observation from one record")
	fun buildsTheObservationFromOneRecord() {
		val observation = record.toDispatchObservation()

		assertThat(observation).isEqualTo(
			DispatchObservation(
				snapshot = snapshot,
				unapprovedTrains = record.queuedTrains,
				innerBlockInputs = record.innerBlockInputs,
				outerBlockInputs = record.outerBlockInputs
			)
		)
		assertThat(observation.snapshot).isSameInstanceAs(snapshot)
	}

	@Test
	@DisplayName("returns the snapshot and the queue of one tick-stamped record (#1354)")
	fun projectsOneTickStampedRecord() {
		val snapshot5 = SimulationSnapshot.EMPTY.copy(simTime = 10.0)
		val record5 = record.copy(tick = 5L, snapshot = snapshot5)

		val observation = record5.toDispatchObservation()

		assertThat(observation.snapshot).isSameInstanceAs(snapshot5)
		assertThat(observation.unapprovedTrains).isSameInstanceAs(record5.queuedTrains)
	}
}
