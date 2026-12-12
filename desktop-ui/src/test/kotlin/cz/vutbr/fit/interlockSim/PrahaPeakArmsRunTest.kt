/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.2 (Issue #1590): the runs of the Praha peak arms.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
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
 * The runs of the Praha peak arms (Issue #1590, acceptance):
 *
 * - the no-disturbance control run (the `prahaHlavniNadraziPeak` wiring with [ArrivalDisturbance.None], the setting
 *   the #1591 golden takes) reaches the 5400 s horizon and ends `NATURAL_COMPLETION`, every train out by its own
 *   exit, every train on its planned station track;
 * - the LLM example `prahaHlavniNadraziPeakAI`, with Ollama unreachable, ends with a recorded end cause;
 * - the same two for the 16-train level of Issue #1643 (`prahaHlavniNadraziLevel16`, `prahaHlavniNadraziLevel16AI`).
 *
 * R51: no live model may drive the peak. The Ollama endpoint of this test's Koin module is a closed local port, so the
 * LLM run never reaches a model, whatever `OLLAMA_BASE_URL` the machine sets.
 */
@Tag("integration-test")
@DisplayName("Praha peak arms (#1590): the control run ends naturally, the LLM run records its end")
class PrahaPeakArmsRunTest : KoinTestBase() {
	private companion object {
		/** The horizon of the peak runs (#1591). */
		const val PEAK_HORIZON = "5400"

		/** A short horizon for the LLM run: only its recorded end cause is asserted. */
		const val SHORT_HORIZON = "60"

		/** A closed local port: no model answers there (R51). */
		const val CLOSED_OLLAMA_ENDPOINT = "http://127.0.0.1:9"
	}

	override fun getTestModule(): Module =
		module {
			includes(testModuleFull)
			single<OllamaExecutorConfig> { OllamaExecutorConfig(ollamaEndpoint = CLOSED_OLLAMA_ENDPOINT) }
		}

	/** Runs the context [build] makes as `example` mode does, with [runsRoot] as the runs root; returns its run JSON. */
	private fun runAndRead(
		runsRoot: Path,
		example: String,
		endTime: String,
		build: () -> DefaultSimulationContext
	): DispatcherRunSnapshot {
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		try {
			get<Main>().runExampleContext(build(), endTime.toDouble(), example)
		} finally {
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
		return DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single()
	}

	@Test
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the no-disturbance peak control run reaches the horizon and ends naturally`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK
		val snapshot =
			runAndRead(runsRoot, example, PEAK_HORIZON) {
				get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
					get(),
					arrayOf("example", example, PEAK_HORIZON),
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					prahaPeakTraffic(0L, ArrivalDisturbance.None)
				) as DefaultSimulationContext
			}
		val railway = snapshot.railwayOutcome
		println("#1590 no-disturbance peak control run: $railway, end cause ${snapshot.endCause}")

		val trains = PrahaPeakTimetable.trains.size.toLong()
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(railway.trainsEntered, name = "trains entered").isEqualTo(trains)
		assertThat(railway.trainsExited, name = "trains exited").isEqualTo(trains)
		assertThat(railway.wrongExits, name = "wrong exits").isEqualTo(0L)
		assertThat(railway.expiredHoldingCount, name = "expired holdings").isEqualTo(0L)
		assertThat(railway.stationTrackUses?.size, name = "planned stops listed").isEqualTo(PrahaPeakTimetable.trains.size)
		assertThat(railway.stationTrackDeviations, name = "station-track deviations").isEqualTo(0L)
	}

	@Test
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the peak LLM example with Ollama unreachable ends with a recorded end cause`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI
		val factory = checkNotNull(get<ExampleRegistry>().examples[example]) { "$example is not registered" }
		val snapshot =
			runAndRead(runsRoot, example, SHORT_HORIZON) {
				factory(get(), arrayOf("example", example, SHORT_HORIZON)) as DefaultSimulationContext
			}
		println("#1590 peak LLM run without Ollama: end cause ${snapshot.endCause}, ${snapshot.railwayOutcome}")

		assertThat(snapshot.example, name = "example").isEqualTo(example)
		assertThat(snapshot.endCause, name = "end cause").isNotNull()
	}

	@Test
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the no-disturbance level-16 control run reaches the horizon and ends naturally`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16
		val snapshot =
			runAndRead(runsRoot, example, PEAK_HORIZON) {
				get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
					get(),
					arrayOf("example", example, PEAK_HORIZON),
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					prahaLevel16Traffic(0L, ArrivalDisturbance.None)
				) as DefaultSimulationContext
			}
		val railway = snapshot.railwayOutcome
		println("#1643 no-disturbance level-16 control run: $railway, end cause ${snapshot.endCause}")

		val trains = PrahaPeakTimetable.Level.LEVEL_16.trains
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(railway.trainsEntered, name = "trains entered").isEqualTo(trains.size.toLong())
		assertThat(railway.trainsExited, name = "trains exited").isEqualTo(trains.size.toLong())
		assertThat(railway.wrongExits, name = "wrong exits").isEqualTo(0L)
		assertThat(railway.stationTrackUses?.map { it.number }?.sorted(), name = "planned stops listed")
			.isEqualTo(trains.map { it.number })
		assertThat(railway.stationTrackDeviations, name = "station-track deviations").isEqualTo(0L)
	}

	@Test
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the level-16 LLM example with Ollama unreachable ends with a recorded end cause`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI
		val factory = checkNotNull(get<ExampleRegistry>().examples[example]) { "$example is not registered" }
		val snapshot =
			runAndRead(runsRoot, example, SHORT_HORIZON) {
				factory(get(), arrayOf("example", example, SHORT_HORIZON)) as DefaultSimulationContext
			}
		println("#1643 level-16 LLM run without Ollama: end cause ${snapshot.endCause}, ${snapshot.railwayOutcome}")

		assertThat(snapshot.example, name = "example").isEqualTo(example)
		assertThat(snapshot.endCause, name = "end cause").isNotNull()
	}
}
