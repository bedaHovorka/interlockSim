/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.9 (Issue #1641): the traffic identity in the run JSON of every arm.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.closedOllamaEndpointModule
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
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
 * The four traffic keys of Issue #1641 (`trafficSeed`, `timetableRevision`, `timetableLevel`, `disturbanceRange`) in
 * the run JSON every arm writes, read back through the production reader (`DefaultRunSnapshotStore.readAll`):
 *
 * - a timetable example carries its seed, `PrahaPeakTimetable.REVISION`, its level and its range;
 * - the no-disturbance peak (the #1591 golden setting) carries the range `NONE`;
 * - a generator example carries only its seed, the three timetable keys `null`;
 * - the rule-based control arm and the synchronous twin carry the seed too (every arm).
 *
 * Short horizons: only the identity is asserted. R51: the one LLM example here runs on a closed Ollama port.
 */
@Tag("integration-test")
@DisplayName("Traffic identity (#1641): every arm writes the traffic seed, and a timetable run its timetable keys")
class TrafficIdentityRunJsonTest : KoinTestBase() {
	private companion object {
		const val HORIZON = "30"

		/** The LLM arms are paced to a multiple of real time, so their horizon is wall time: keep it short (Issue #1821). */
		const val LLM_HORIZON = "10"
	}

	override fun getTestModule(): Module = module { includes(testModuleFull) }

	/** R51: the closed Ollama port wins over whatever the included modules bind (as in [PrahaPeakArmsRunTest]). */
	override fun getOverrideModule(): Module = closedOllamaEndpointModule

	private fun runAndRead(
		runsRoot: Path,
		example: String,
		horizon: String = HORIZON,
		build: () -> DefaultSimulationContext
	): DispatcherRunSnapshot {
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		try {
			get<Main>().runExampleContext(build(), horizon.toDouble(), example)
		} finally {
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
		return DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single()
	}

	private fun registered(
		runsRoot: Path,
		example: String,
		seed: Long? = null,
		horizon: String = HORIZON
	): DispatcherRunSnapshot {
		val factory = checkNotNull(get<ExampleRegistry>().examples[example]) { "$example is not registered" }
		val args = listOfNotNull("example", example, horizon, seed?.toString()).toTypedArray()
		return runAndRead(runsRoot, example, horizon) { factory(get(), args) as DefaultSimulationContext }
	}

	private fun assertIdentity(
		snapshot: DispatcherRunSnapshot,
		trafficSeed: Long?,
		level: String?,
		range: String?
	) {
		assertThat(snapshot.trafficSeed, name = "trafficSeed").isEqualTo(trafficSeed)
		assertThat(snapshot.timetableRevision, name = "timetableRevision")
			.isEqualTo(level?.let { PrahaPeakTimetable.REVISION })
		assertThat(snapshot.timetableLevel, name = "timetableLevel").isEqualTo(level)
		assertThat(snapshot.disturbanceRange, name = "disturbanceRange").isEqualTo(range)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the peak control arm carries its seed, the revision, PEAK and NORMAL`(
		@TempDir runsRoot: Path
	) {
		assertIdentity(registered(runsRoot, ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK, seed = 1L), 1L, "PEAK", "NORMAL")
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the peak LLM example carries its seed apart from the LLM sampling seed`(
		@TempDir runsRoot: Path
	) {
		val snapshot = registered(runsRoot, ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI, seed = 1L, horizon = LLM_HORIZON)

		assertIdentity(snapshot, 1L, "PEAK", "NORMAL")
		val header = checkNotNull(snapshot.commandStream) { "the LLM example records its command stream" }.header
		assertThat(snapshot.trafficSeed, name = "trafficSeed = ReplayHeader.seed").isEqualTo(header.seed)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the level-16 control arm carries LEVEL_16 and NORMAL`(
		@TempDir runsRoot: Path
	) {
		assertIdentity(
			registered(runsRoot, ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16, seed = 5L),
			5L,
			"LEVEL_16",
			"NORMAL"
		)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the late-and-bunched control arm carries LEVEL_16 and LATE_AND_BUNCHED`(
		@TempDir runsRoot: Path
	) {
		assertIdentity(
			registered(runsRoot, ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED, seed = 7L),
			7L,
			"LEVEL_16",
			"LATE_AND_BUNCHED"
		)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the no-disturbance peak carries the range NONE`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK
		val snapshot =
			runAndRead(runsRoot, example) {
				get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
					get(),
					arrayOf("example", example, HORIZON),
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					prahaPeakTraffic(0L, ArrivalDisturbance.None)
				) as DefaultSimulationContext
			}

		assertIdentity(snapshot, 0L, "PEAK", "NONE")
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a generator example carries only its seed`(
		@TempDir runsRoot: Path
	) {
		assertIdentity(registered(runsRoot, ExampleNames.PRAHA_HLAVNI_NADRAZI, seed = 3L), 3L, null, null)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the synchronous twin carries the seed of its loop`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.CERVENY_UJEZD_SYNC
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		val snapshot =
			runAndRead(runsRoot, example) {
				(factory(get(), arrayOf("example", example, HORIZON)) as DefaultSimulationContext).also {
					it.scope.declare<cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore>(
						DefaultRunSnapshotStore(runsRoot)
					)
				}
			}

		assertIdentity(snapshot, 0L, null, null)
	}

	/**
	 * The #1641 review round: a replay publishes the traffic identity of the recording's seed, not the default
	 * generator's — the replay target derives its [TrafficIdentity] from the replay header's seed (`replayTargetOf`'s
	 * generator branches copy the default traffic with the recorded seed), so a recording whose header carries a
	 * nonzero seed replays with a matching `trafficSeed` instead of the default's 0.
	 */
	@Test
	@Timeout(value = 240, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a replay of the generator LLM twin publishes the recorded seed as the traffic identity`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.CERVENY_UJEZD_AI
		val snapshot = registered(runsRoot, example, horizon = LLM_HORIZON)
		assertIdentity(snapshot, 0L, null, null)
		val stream = checkNotNull(snapshot.commandStream) { "the LLM arm records its stream" }
		val recording = stream.toRecording()
		val reseeded = recording.copy(header = recording.header.copy(seed = 5L))

		val replay = get<ExampleRegistry>().replayContext(get(), example, reseeded) as DefaultSimulationContext
		try {
			assertThat(
				replay.scope.publishedOrNull<TrafficIdentity>(),
				name = "replay traffic identity carries the recorded seed"
			).isEqualTo(TrafficIdentity.generator(5L))
		} finally {
			replay.close()
		}
	}
}
