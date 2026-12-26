/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.5 (Issue #1642): control runs of the late-and-bunched range on the 16-train level.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.timetable.LateAndBunched
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.test.get

/**
 * The late-and-bunched range (Issue #1642) on control runs of the 16-train level with the synchronous rule-based
 * dispatcher, to the 7200 s horizon: one seed gives byte-equal event lists, and no train starts from its station track
 * before max(planned departure, stand + minimum dwell), however late it came in.
 */
@Tag("integration-test")
class PrahaLateBunchedRunTest : KoinTestBase() {
	private companion object {
		const val END_TIME: Long = 7200L
	}

	/** What one control run of [seed] gave: its journey events and the trains that moved before their ready second. */
	private data class Run(
		val events: List<String>,
		val earlyStarts: List<String>,
		val wrongReadies: List<String>
	)

	private fun run(seed: Long): Run {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts()
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				plannedArrivals = PlannedArrivals { PlannedEntries.ofLateAndBunched(LateAndBunched(seed)) }
			)
		wireSynchronousDispatcher(ctx, loop)
		ctx.setMainProcess(loop)
		val names = mutableMapOf<String, Int>()
		val events = mutableListOf<String>()
		val stands = mutableMapOf<String, TrainJourneyEvent.StoodOnStationTrack>()
		ctx.onTrainJourneyEvent { event ->
			val ordinal = names.getOrPut(event.trainId) { names.size + 1 }
			events += "$ordinal ${event::class.simpleName} ${event.time} ${event.toString().substringAfter(event.trainId)}"
			if (event is TrainJourneyEvent.StoodOnStationTrack) stands[event.trainId] = event
		}
		val earlyStarts = mutableListOf<String>()
		val readies = mutableMapOf<String, Double>()
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		loop.controlStepListener =
			ControlStepListener {
				val now = Process.time()
				for (train in loop.getApprovedTrains()) {
					val ready = train.plannedReadySecond ?: continue
					readies[train.name] = ready
					if (train.getVelocity() > 0.0 && now < ready) earlyStarts += "${train.name} at $now (ready $ready)"
				}
				dispatcherStep.onControlStep()
			}
		ctx.run()
		val entries = PlannedEntries.ofLateAndBunched(LateAndBunched(seed)).associateBy { it.number }
		val wrongReadies =
			stands.values.mapNotNull { stand ->
				val entry = entries.getValue(stand.number)
				val expected = maxOf(entry.plannedDepartureSecond, stand.time + entry.minimumDwellSeconds)
				val ready = readies[stand.trainId]
				if (ready != null && ready != expected) "${stand.trainId}: ready $ready, expected $expected" else null
			}
		return Run(events, earlyStarts, wrongReadies)
	}

	@ParameterizedTest(name = "seed {0}")
	@ValueSource(longs = [0L, 3L])
	fun `one seed gives one event list and no train leaves before its planned departure or minimum dwell`(seed: Long) {
		val first = run(seed)
		val again = run(seed)

		assertThat(first.events, name = "events of seed $seed").isNotEmpty()
		assertThat(again.events, name = "second run of seed $seed").isEqualTo(first.events)
		assertThat(first.earlyStarts, name = "trains that moved before their ready second").isEmpty()
		assertThat(first.wrongReadies, name = "ready seconds off max(planned departure, stand + minimum dwell)").isEmpty()
	}
}
