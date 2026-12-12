/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.10 (Issue #1655): the own-exit clock does not run during a planned dwell.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.test.get

/**
 * The own-exit clock of Issue #1299 ([BlockInputObservation.destinationWaitSeconds]) during a planned dwell
 * (Issue #1655; traffic-simulation-expert ruling on #1591, section 4.1): dwell time does not count. The pick is never
 * consulted while the train awaits its planned departure, so the shell reports no wait then, and the clock starts
 * from 0 at the ready second (re-initialised, not frozen).
 *
 * Without this a dwell longer than [ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS] with the own exit busy at
 * the ready second would skip the #1299 wait at once. The seeds are the Praha peak runs of the #1591 measurement whose
 * own-exit readings rose above 96 s inside a planned dwell (seeds 0, 3, 16, 26), with the synchronous rule-based
 * dispatcher. A sampler reads every block input at every control step.
 */
@Tag("integration-test")
class OwnExitClockPlannedDwellTest : KoinTestBase() {
	private companion object {
		const val END_TIME: Long = 5400L
	}

	@ParameterizedTest(name = "normal range seed {0}")
	@ValueSource(longs = [0L, 3L, 16L, 26L])
	fun `the own-exit clock of a planned train counts from its ready second`(seed: Long) {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts()
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				plannedArrivals =
					PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains, ArrivalDisturbance.Normal(seed)) }
			)
		wireSynchronousDispatcher(ctx, loop)
		ctx.setMainProcess(loop)
		val duringDwell = mutableListOf<String>()
		val beforeReady = mutableListOf<String>()
		var readingsAfterReady = 0
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		loop.controlStepListener =
			ControlStepListener {
				val now = Process.time()
				val trains = loop.getApprovedTrains().associateBy { it.name }
				for (input in loop.getInnerBlockInputs() + loop.getOuterBlockInputs()) {
					val wait = input.destinationWaitSeconds ?: continue
					val reading = "${input.ownerTrainId} at ${input.towardSemaphoreName}: $wait s at second $now"
					if (input.ownerAwaitsPlannedDeparture) duringDwell += reading
					val ready = trains[input.ownerTrainId]?.plannedReadySecond ?: continue
					readingsAfterReady++
					if (wait > now - ready) beforeReady += "$reading (ready $ready)"
				}
				dispatcherStep.onControlStep()
			}

		ctx.run()

		assertThat(duringDwell, name = "own-exit readings while the train awaits its planned departure").isEmpty()
		assertThat(beforeReady, name = "own-exit waits that started before the ready second").isEmpty()
		assertThat(readingsAfterReady, name = "own-exit readings of planned trains").isGreaterThan(0)
	}
}
