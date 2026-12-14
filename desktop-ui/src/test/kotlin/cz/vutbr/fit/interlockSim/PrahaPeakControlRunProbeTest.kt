/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.3 (Issue #1591): the unit tests of the Praha peak control-run probe.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.prop
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.TrainMotionState
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * The unit tests of the probe's two read contracts ([PrahaPeakControlRunProbe]):
 *
 * - the stand state of a standing train comes from the sample's motion state (`STATION_DWELL` reads
 *   `DWELLING`), not from the awaiting flag: a train stopped on its approach stays `NEITHER` while the flag
 *   is already true, so its signal wait stays in the ready-train summaries (PR #1654 review);
 * - the control-step sample is recorded after the wired step ran (`PostStepWorkRecorder`), the order the
 *   idle-work trigger reads the predicate in.
 */
@DisplayName("the Praha peak control-run probe (Issue #1591)")
class PrahaPeakControlRunProbeTest {
	/** One planner call of the rows below, no decisions. */
	private fun probeOf(
		readings: List<TrainPositionReading> = emptyList(),
		unapproved: List<QueuedTrainObservation> = emptyList(),
		innerInputs: List<BlockInputObservation> = emptyList()
	): PrahaPeakControlRunProbe =
		PrahaPeakControlRunProbe().also { probe ->
			probe.onPlan(
				DispatchObservation.from(
					simTime = SIM_TIME,
					trainPositions = readings,
					unapprovedTrains = unapproved,
					innerBlockInputs = innerInputs,
					outerBlockInputs = emptyList()
				),
				emptyList()
			)
		}

	/** One hand-built reading of a standing train. */
	private fun reading(
		trainId: String,
		frontSectionName: String?,
		state: TrainMotionState?
	): TrainPositionReading =
		TrainPositionReading(
			trainId = trainId,
			velocity = 0.0,
			acceleration = 0.0,
			totalDistance = 0.0,
			frontSectionName = frontSectionName,
			state = state
		)

	/** One input owned by [ownerTrainId] that the train approaches, optionally awaiting its planned departure. */
	private fun approachInput(
		ownerTrainId: String,
		awaitsPlannedDeparture: Boolean
	): BlockInputObservation =
		BlockInputObservation(
			blockId = "bd-approach",
			towardSemaphoreName = "S4",
			state = TrackFacility.State.OCCUPIED,
			ownerTrainId = ownerTrainId,
			isApproachingThisInput = true,
			pathSetUpTowardThisInput = false,
			pathAlreadyExtendedBeyond = false,
			ownerAwaitsPlannedDeparture = awaitsPlannedDeparture
		)

	@Test
	fun `the sampled station dwell reads DWELLING`() {
		val probe = probeOf(readings = listOf(reading("T1", "bd-dwell", TrainMotionState.STATION_DWELL)))

		assertThat(probe.standSamples)
			.single()
			.prop(PrahaPeakControlRunProbe.StandSample::state)
			.isEqualTo(PrahaPeakControlRunProbe.WaitState.DWELLING)
	}

	@Test
	fun `a train stopped on its approach stays NEITHER while its owner awaits the planned departure`() {
		val probe =
			probeOf(
				readings = listOf(reading("T1", "bd-approach", TrainMotionState.STANDING)),
				innerInputs = listOf(approachInput("T1", awaitsPlannedDeparture = true))
			)

		assertThat(probe.standSamples)
			.single()
			.prop(PrahaPeakControlRunProbe.StandSample::state)
			.isEqualTo(PrahaPeakControlRunProbe.WaitState.NEITHER)
	}

	@Test
	fun `a train whose motion state the sampler did not set stays NEITHER`() {
		val probe = probeOf(readings = listOf(reading("T1", null, state = null)))

		assertThat(probe.standSamples)
			.single()
			.prop(PrahaPeakControlRunProbe.StandSample::state)
			.isEqualTo(PrahaPeakControlRunProbe.WaitState.NEITHER)
	}

	@Test
	fun `a queued train reads QUEUED and records its journey`() {
		val probe =
			probeOf(
				unapproved =
					listOf(
						QueuedTrainObservation(
							trainId = "T2",
							destinationInOutName = "exit-vltavska",
							entryInOutName = "entry-smichov"
						)
					)
			)

		val sample = assertThat(probe.standSamples).single()
		sample
			.prop(PrahaPeakControlRunProbe.StandSample::state)
			.isEqualTo(PrahaPeakControlRunProbe.WaitState.QUEUED)
		sample
			.prop(PrahaPeakControlRunProbe.StandSample::location)
			.isEqualTo("queue at entry-smichov")
		assertThat(probe.journeys.keys).single().isEqualTo("T2")
		assertThat(probe.journeys["T2"]).isEqualTo("entry-smichov" to "exit-vltavska")
	}

	@Test
	fun `the recorder reads the actionable work after the delegate step ran`() {
		val effects = mutableListOf<String>()

		PrahaPeakControlRunProbe
			.PostStepWorkRecorder(
				ControlStepListener { effects += "step" },
				{
					effects += "read"
					true
				}
			) {}
			.onControlStep()

		assertThat(effects).isEqualTo(listOf("step", "read"))
	}

	@ParameterizedTest
	@ValueSource(booleans = [true, false])
	fun `the recorder records the value it read`(actionableWork: Boolean) {
		val recorded = mutableListOf<PrahaPeakControlRunProbe.StepSample>()

		PrahaPeakControlRunProbe
			.PostStepWorkRecorder(
				ControlStepListener { },
				{ actionableWork }
			) { recorded += it }
			.onControlStep()

		assertThat(recorded)
			.single()
			.prop(PrahaPeakControlRunProbe.StepSample::actionable)
			.isEqualTo(actionableWork)
	}
}

private const val SIM_TIME = 1.0
