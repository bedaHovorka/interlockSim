/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.3 (Issue #1591): the CI golden of the Praha peak control arm.
 */
package cz.vutbr.fit.interlockSim

import assertk.all
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The railway outcome of the rule-based control arm on the Praha peak timetable, pinned per run (Issue #1591,
 * Goal 9B SP13.3): the peak twin of [ControlArmGoldenOutcomeTest], in its own class so the low-traffic golden stays
 * as it is.
 *
 * Each run is the `prahaHlavniNadraziPeak` wiring ([ExampleRegistry.ruleBasedAgentShuntingLoopExample] on the
 * Station variant with [prahaPeakTraffic]) run through [Main.runExampleContext] to [PEAK_HORIZON] s, as
 * `java -jar interlockSim.jar example prahaHlavniNadraziPeak 5400 <seed>` runs it for a seed of the normal range;
 * the no-disturbance row ([ArrivalDisturbance.None]) has no CLI form. The run JSON is read back from a temporary
 * runs root. The figures: trains entered and exited, exits by the timetabled InOut, the wrong-out classes (class A
 * blind, class A fallback, class B), `blockTransitions`, the failed reservations, the end cause, and the station
 * track each timetable train stood on (train number, planned track, used track) with the count of deviations.
 *
 * The rule-based arm is byte-identical run to run, so one run per row is enough. Train names are not pinned (a
 * process-wide counter names them); the station-track rows are keyed by the timetable train number.
 *
 * CI budget: one peak run takes about 6 s of wall time; the class runs [GOLDEN] (11 rows) in well under 2 min and
 * must stay under 5 min of the 45 min CI job. A seed beyond that budget belongs to a `heavy-test` class
 * (`PrahaPeakControlArmMeasurementTest` measures seeds 0 to 29 by hand).
 *
 * **Rule: the golden values are never re-recorded without a traffic-simulation-expert ruling in the PR that changes
 * them** (as for [ControlArmGoldenOutcomeTest]).
 *
 * @since Issue #1591 (Goal 9B SP13.3)
 */
@Tag("integration-test")
@DisplayName("Praha peak control-arm golden (#1591): the rule-based arm moves the same trains on every run")
class PrahaPeakControlArmGoldenTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** The pinned railway outcome of one peak control-arm run. */
	data class PeakOutcome(
		val trainsEntered: Long,
		val trainsExited: Long,
		val ownInOutExits: Long,
		val classABlind: Int,
		val classAFallback: Int,
		val classB: Int,
		val blockTransitions: Long,
		val failedReservations: Long,
		val endCause: RunEndCause,
		val stationTrackDeviations: Long,
		/** `number:planned>used` per timetable train, in train-number order. */
		val stationTracks: List<String>
	)

	/** One golden row: the seed of the normal range (`null`: no disturbance) and its outcome. */
	data class GoldenRun(
		val seed: Long?,
		val expected: PeakOutcome
	) {
		val label: String get() = if (seed == null) "no disturbance" else "normal range seed $seed"

		override fun toString(): String = label
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("goldenRuns")
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the peak control arm run reproduces its golden outcome`(
		golden: GoldenRun,
		@TempDir runsRoot: Path
	) {
		val (outcome, snapshot) = runPeakControlArm(golden.seed, runsRoot)
		logger.info { "Peak control-arm golden run ${golden.label}: $outcome" }

		assertThat(snapshot.example, name = "${golden.label}: example").isEqualTo(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK)
		assertThat(outcome, name = golden.label).all {
			prop(PeakOutcome::trainsEntered).isEqualTo(golden.expected.trainsEntered)
			prop(PeakOutcome::trainsExited).isEqualTo(golden.expected.trainsExited)
			prop(PeakOutcome::ownInOutExits).isEqualTo(golden.expected.ownInOutExits)
			prop(PeakOutcome::classABlind).isEqualTo(golden.expected.classABlind)
			prop(PeakOutcome::classAFallback).isEqualTo(golden.expected.classAFallback)
			prop(PeakOutcome::classB).isEqualTo(golden.expected.classB)
			prop(PeakOutcome::blockTransitions).isEqualTo(golden.expected.blockTransitions)
			prop(PeakOutcome::failedReservations).isEqualTo(golden.expected.failedReservations)
			prop(PeakOutcome::endCause).isEqualTo(golden.expected.endCause)
			prop(PeakOutcome::stationTrackDeviations).isEqualTo(golden.expected.stationTrackDeviations)
			prop(PeakOutcome::stationTracks).isEqualTo(golden.expected.stationTracks)
		}
	}

	private fun runPeakControlArm(
		seed: Long?,
		runsRoot: Path
	): Pair<PeakOutcome, DispatcherRunSnapshot> {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK
		val disturbance = if (seed == null) ArrivalDisturbance.None else ArrivalDisturbance.Normal(seed)
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		val loop =
			try {
				val context =
					get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
						get(),
						arrayOf("example", example, PEAK_HORIZON),
						BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
						prahaPeakTraffic(seed ?: 0L, disturbance)
					) as DefaultSimulationContext
				val loop = context.mainProcess as ShuntingLoop
				get<Main>().runExampleContext(context, PEAK_HORIZON.toDouble(), example)
				loop
			} finally {
				if (previous == null) {
					System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
				} else {
					System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
				}
			}
		val snapshot = DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single()
		val railway = snapshot.railwayOutcome
		val label = seed?.let { "seed $it" } ?: "no disturbance"

		fun figure(
			value: Long?,
			field: String
		): Long = checkNotNull(value) { "$label: $field missing from the run JSON" }
		val exited = figure(railway.trainsExited, "trainsExited")
		val outcome =
			PeakOutcome(
				trainsEntered = figure(railway.trainsEntered, "trainsEntered"),
				trainsExited = exited,
				ownInOutExits = exited - figure(railway.wrongExits, "wrongExits"),
				classABlind = loop.getWrongOutClassA() - loop.getWrongOutClassAFallback(),
				classAFallback = loop.getWrongOutClassAFallback(),
				classB = loop.getWrongOutClassB(),
				blockTransitions = figure(railway.blockTransitions, "blockTransitions"),
				failedReservations = figure(railway.failedReservations, "failedReservations"),
				endCause = checkNotNull(snapshot.endCause) { "$label: endCause missing from the run JSON" },
				stationTrackDeviations = figure(railway.stationTrackDeviations, "stationTrackDeviations"),
				stationTracks =
					checkNotNull(railway.stationTrackUses) { "$label: stationTrackUses missing from the run JSON" }
						.sortedBy { it.number }
						.map { "${it.number}:${it.plannedTrack}>${it.usedTrack}" }
			)
		return outcome to snapshot
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The horizon of a peak run of the normal range (railway-civil-engineer ruling, 2026-12-08). */
		private const val PEAK_HORIZON = "5400"

		/**
		 * The station-track rows of a run: every timetable train in train-number order, except [notStood] (trains that
		 * never stood on a station track before the run ended), on its planned track or on the track [deviations]
		 * names for it.
		 */
		private fun stationTracks(
			deviations: Map<Int, String> = emptyMap(),
			notStood: Set<Int> = emptySet()
		): List<String> =
			PrahaPeakTimetable.trains
				.filter { it.number !in notStood }
				.map { "${it.number}:${it.plannedTrack}>${deviations[it.number] ?: it.plannedTrack}" }

		/** A run that completes the 24 trains of the timetable naturally. */
		private fun complete(
			seed: Long?,
			ownInOutExits: Long = 24,
			classAFallback: Int = 0,
			deviations: Map<Int, String> = emptyMap()
		) = GoldenRun(
			seed,
			PeakOutcome(
				trainsEntered = 24,
				trainsExited = 24,
				ownInOutExits = ownInOutExits,
				classABlind = 0,
				classAFallback = classAFallback,
				classB = 0,
				blockTransitions = 48,
				failedReservations = 0,
				endCause = RunEndCause.NATURAL_COMPLETION,
				stationTrackDeviations = deviations.size.toLong(),
				stationTracks = stationTracks(deviations)
			)
		)

		/**
		 * A run the 180 s error stop of `Train.waitForPathOrReportStall` ends early (Issue #1591 finding: a train waits
		 * at a home signal while both station tracks it can reach are occupied by dwelling trains).
		 */
		private fun stopped(
			seed: Long,
			entered: Long,
			exited: Long,
			blockTransitions: Long,
			deviations: Map<Int, String>,
			notStood: Set<Int>
		) = GoldenRun(
			seed,
			PeakOutcome(
				trainsEntered = entered,
				trainsExited = exited,
				ownInOutExits = exited,
				classABlind = 0,
				classAFallback = 0,
				classB = 0,
				blockTransitions = blockTransitions,
				failedReservations = 0,
				endCause = RunEndCause.TERMINATED_EARLY,
				stationTrackDeviations = deviations.size.toLong(),
				stationTracks = stationTracks(deviations, notStood)
			)
		)

		/**
		 * The golden values, one row per run: no disturbance and the seeds 0 to 9 of the normal range, recorded on the
		 * PR #1652 head 559f10ee and re-recorded by Issue #1655 (traffic-simulation-expert ruling on #1591, section 2:
		 * the steering leaf flips seeds 2 and 5 to natural completion). Never re-recorded without a
		 * traffic-simulation-expert ruling in the PR that changes them (see the class KDoc). Since #1655 seed 4 ends
		 * early by the 180 s error stop: train 8 (S-Vin-2 > N-Lib-2) now waits at the south home signal for a track
		 * toward its exit while both are taken by dwelling trains, instead of leaving by the wrong exit; it stays
		 * pinned as a labelled tripwire until the owner rules on the horizon (the ruling's conditional owner stop).
		 */
		val GOLDEN: List<GoldenRun> =
			listOf(
				complete(seed = null),
				complete(seed = 0),
				complete(seed = 1),
				complete(seed = 2),
				complete(
					seed = 3,
					deviations = mapOf(4 to "k6", 6 to "k5", 11 to "k6", 14 to "k2", 20 to "k1", 24 to "k5")
				),
				stopped(
					seed = 4,
					entered = 10,
					exited = 4,
					blockTransitions = 13,
					deviations = emptyMap(),
					notStood = setOf(4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 19, 20, 21, 23, 24)
				),
				complete(seed = 5, deviations = mapOf(14 to "k2", 20 to "k1")),
				complete(seed = 6),
				complete(seed = 7, deviations = mapOf(2 to "k6", 3 to "k6")),
				complete(seed = 8),
				complete(seed = 9, deviations = mapOf(9 to "k2"))
			)

		@JvmStatic
		fun goldenRuns(): List<GoldenRun> = GOLDEN
	}
}
