/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.8 (Issue #1640): the capacity per through route at wiring and in the run JSON.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.ThroughRouteCapacityUseOutcome
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.ports.PairCapacity
import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.closedOllamaEndpointModule
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The capacity per through route of Issue #1640 at the #1644 wiring seam (`installTrainPlan`): every shunting-loop
 * wiring builds it, the rule-based arms included, from one builder, for the traffic's train length and the plan's
 * no-platform set; and the run JSON records the figures of the timetable pairs its trains used. R51: the one LLM
 * example here is only built, never run.
 */
@DisplayName("Capacity per through route (#1640): built at wiring for every arm and recorded in the run JSON")
class ThroughRouteCapacityWiringTest : KoinTestBase() {
	private companion object {
		const val HORIZON = "600"
	}

	override fun getTestModule(): Module = module { includes(testModuleFull) }

	/** R51: the closed Ollama port wins over whatever the included modules bind (as in [PrahaPeakArmsRunTest]). */
	override fun getOverrideModule(): Module = closedOllamaEndpointModule

	private fun capacityOf(name: String): ThroughRouteCapacity {
		val context = createExampleContextFromMap(get<ExampleRegistry>().examples, get(), name).tracked()
		return checkNotNull(context.scope.publishedOrNull<ThroughRouteCapacity>()) { "$name published no capacity" }
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the Praha peak arms hold one value with the R49 case and k9 without a platform`() {
		val control = capacityOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK)

		assertThat(control.trainLengthMetres).isEqualTo(PrahaPeakTimetable.TRAIN_LENGTH)
		assertThat(control.pairOf("N-Lib-2", "S-Vrs-3"), name = "R49 train #10: 1 for this route")
			.isEqualTo(PairCapacity(listOf("k4"), passengerStopCapacity = 1, usableCapacity = 1))
		assertThat(control.pairOf("N-Bypass", "S-Bypass"), name = "k9 has no platform")
			.isEqualTo(PairCapacity(listOf("k9"), passengerStopCapacity = 0, usableCapacity = 1))
		assertThat(capacityOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI), name = "the LLM arm reads the same value")
			.isEqualTo(control)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a rule-based generator example holds the value for 40 m trains`() {
		val capacity = capacityOf(ExampleNames.SHUNTING_LOOP)

		assertThat(capacity.trainLengthMetres).isEqualTo(40.0)
		assertThat(capacity.pairOf("A", "B"))
			.isEqualTo(PairCapacity(listOf("k1", "k2"), passengerStopCapacity = 2, usableCapacity = 2))
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a generator-based Praha example holds the value with k9 counted as a platform`() {
		// Ruling decision 1 (issue #1640): the no-platform set comes from the plan; a traffic with TrainPlan.EMPTY
		// has an empty set, so the generator-based Praha station records k9 as a passenger-stop track. The pin keeps
		// that provenance explicit: the recorded passenger-stop figures are exact for the timetable traffics (the
		// campaign tables) and degraded to this shape for the EMPTY-plan traffics, by ruling.
		val capacity = capacityOf(ExampleNames.PRAHA_HLAVNI_NADRAZI)

		assertThat(capacity.trainLengthMetres, name = "the generator train length").isEqualTo(40.0)
		assertThat(capacity.pairOf("N-Bypass", "S-Bypass"), name = "k9 without a timetable counts as a platform")
			.isEqualTo(PairCapacity(listOf("k9"), passengerStopCapacity = 1, usableCapacity = 1))
	}

	@Test
	@Tag("integration-test")
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the peak control arm records the capacity of the pair its first train used`(
		@TempDir runsRoot: Path
	) {
		val snapshot = runAndRead(runsRoot, ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK)
		val outcome = checkNotNull(snapshot.railwayOutcome)

		val used = checkNotNull(outcome.throughRouteCapacityUsed) { "the JVM wiring records the capacity" }

		// Within 07:00-07:10 train #1 (07:00, N-Vys-1 -> S-Vrs-1, k5 or k6) is queued, whatever its lateness.
		assertThat(used["N-Vys-1>S-Vrs-1"], name = "train #1's pair").isEqualTo(ThroughRouteCapacityUseOutcome(2L, 2L))
		val capacity = capacityOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK)
		used.forEach { (key, use) ->
			val (entry, exit) = key.split(">")
			val pair = checkNotNull(capacity.pairOf(entry, exit)) { "$key is no InOut pair" }
			assertThat(use, name = key)
				.isEqualTo(ThroughRouteCapacityUseOutcome(pair.passengerStopCapacity.toLong(), pair.usableCapacity.toLong()))
		}
		assertThat(outcome.topologyCapacity, name = "beside the 9 tracks of the station").isEqualTo(9L)
	}

	private fun runAndRead(
		runsRoot: Path,
		example: String
	): DispatcherRunSnapshot {
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		try {
			val factory = checkNotNull(get<ExampleRegistry>().examples[example]) { "$example is not registered" }
			val context = factory(get(), arrayOf("example", example, HORIZON)) as DefaultSimulationContext
			get<Main>().runExampleContext(context, HORIZON.toDouble(), example)
		} finally {
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
		return DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single()
	}
}
