/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Issue #1415 (Goal 9B SP4, #1467 spec §7): the queue facet's [QueuedTrainObservation.entryInOutName]
 * equals the live entry InOut of every queued train at every control step, on the Červený Újezd
 * control arm (4 InOuts, the station where the entry is ambiguous from the destination alone).
 *
 * The loop is built by hand with the synchronous rule-based wiring ([wireSynchronousDispatcher]),
 * 600 s, seeds 0 to 2, with the admission cap at one train: the `cervenyUjezd` example admits every
 * train within one control step, so its queue never holds two trains, and the queue facet would be
 * compared on single-entry lists only.
 *
 * The oracle is the [TrainJourneyEvent] stream, collected on the simulation thread: a
 * [TrainJourneyEvent.Queued] appends `trainId to entryInOut`, a [TrainJourneyEvent.Admitted] removes
 * the train. It is independent of the loop's queue and of the new field. It equals the live
 * `Train.timetableOriginName`, because a queued train's timetable cannot be reversed
 * (`Train.reverseDirection` acts on a running train only).
 *
 * The comparison runs as a decorator of the control-step listener, installed after all other wiring,
 * so under spec rule P3 it is the first code after publication. Mismatches are collected and asserted
 * after the run: a throw inside the listener would end the run (`MainProcessFailureRunEndTest`).
 *
 * Non-vacuous: compared queue readings > 0, a tick with two or more queued trains, at least two
 * distinct entries seen, every entry non-blank and one of the network's InOuts.
 *
 * @since Issue #1415 (Goal 9B SP4)
 */
@DisplayName("Snapshot queued-train entry InOut equals the live queue at every control step")
class QueuedTrainEntryLiveEqualityTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@ParameterizedTest(name = "seed {0}")
	@ValueSource(longs = [0L, 1L, 2L])
	@Timeout(value = 300, unit = TimeUnit.SECONDS)
	fun `cervenyUjezd queued entry equals the journey-event queue at every tick`(seed: Long) {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.CERVENY_UJEZD_XML, get()).tracked()
		ctx.getInOuts() // initialize dynamic wrappers
		val loop = ShuntingLoop(ctx, END_TIME, maxConcurrentTrains = ADMISSION_CAP, seed = seed)
		wireSynchronousDispatcher(ctx, loop)
		ctx.setMainProcess(loop)
		val inOutNames = ctx.getInOuts().map { it.name }.toSet()

		val oracle = mutableListOf<Pair<String, String>>()
		ctx.onTrainJourneyEvent { event ->
			when (event) {
				is TrainJourneyEvent.Queued -> oracle += event.trainId to event.entryInOut
				is TrainJourneyEvent.Admitted -> oracle.removeAll { it.first == event.trainId }
				is TrainJourneyEvent.Exited, is TrainJourneyEvent.StoodOnStationTrack -> Unit
			}
		}

		val mismatches = mutableListOf<String>()
		var comparedReadings = 0
		var multiQueueTicks = 0
		val entriesSeen = mutableSetOf<String>()
		val dispatcherStep = checkNotNull(loop.controlStepListener) { "cervenyUjezd wires no control-step listener" }
		loop.controlStepListener =
			ControlStepListener {
				val published = loop.latestDispatchLoopSnapshot()
				val readings = published.queuedTrains.map { it.trainId to it.entryInOutName }
				if (readings != oracle) mismatches += "tick ${published.tick}: published $readings != live $oracle"
				for ((train, entry) in readings) {
					if (entry.isBlank() || entry !in inOutNames) mismatches += "tick ${published.tick}: $train entry '$entry'"
					entriesSeen += entry
				}
				comparedReadings += readings.size
				if (readings.size >= 2) multiQueueTicks++
				dispatcherStep.onControlStep()
			}

		ctx.run()

		assertThat(mismatches, name = "snapshot vs live queue mismatches").isEmpty()
		assertThat(comparedReadings, name = "compared queue readings").isGreaterThan(0)
		assertThat(multiQueueTicks, name = "ticks with two or more queued trains").isGreaterThan(0)
		assertThat(entriesSeen.size, name = "distinct entry InOuts seen").isGreaterThanOrEqualTo(2)
	}

	private companion object {
		const val END_TIME: Long = 600L

		/** One train at a time, so that later trains queue behind it. */
		const val ADMISSION_CAP: Int = 1
	}
}
