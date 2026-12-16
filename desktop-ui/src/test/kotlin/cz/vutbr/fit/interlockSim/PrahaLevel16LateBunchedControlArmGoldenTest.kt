/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.5 (Issue #1642): the CI golden of the control arm on the late-and-bunched range.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.PrahaPeakControlArmGoldenTest.PeakOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.LateAndBunched
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.koin.core.module.Module
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The railway outcome of the rule-based control arm on the late-and-bunched range of the 16-train level, pinned per
 * seed (Issue #1642, Goal 9B SP13.5), in the shape of the peak golden [PrahaPeakControlArmGoldenTest] (trains entered
 * and exited, exits by the timetabled InOut, the wrong-out classes, `blockTransitions`, the failed reservations, the
 * end cause, the station track each train stood on with the count of deviations), plus per seed the draw: the bunch
 * (entry InOut and trains, or no bunch), the 3 trains of the 300-1200 s group and the long-late train.
 *
 * Each run is the `prahaHlavniNadraziLevel16LateBunched` wiring ([ExampleRegistry.ruleBasedAgentShuntingLoopExample]
 * on the Station variant with [prahaLevel16LateBunchedTraffic]) to the horizon of [HORIZON] s (railway-civil-engineer,
 * 2026-12-08: a train 1800 s late enters at about 5100 s), as
 * `java -jar interlockSim.jar example prahaHlavniNadraziLevel16LateBunched 7200 <seed>` runs it. A run that ends by the
 * 180 s `errorStop` of `Train.waitForPathOrReportStall` is pinned as [RunEndCause.TERMINATED_EARLY], never hidden.
 *
 * This arm is reported in its own right and is never the exit gate (R45): it has no `ExitPassBars` entry.
 *
 * CI budget: one run takes about 3-5 s of wall time; the class runs [GOLDEN] (seeds 0-9) in about a minute and must
 * stay under 2 min of the 45 min CI job. Seeds 10 to 29 belong to the `heavy-test` measurement
 * (`PrahaPeakControlArmMeasurementTest`, `measure the level-16 late-and-bunched control arm`).
 *
 * **Rule: the golden values are never re-recorded without a traffic-simulation-expert ruling in the PR that changes
 * them** (as for [ControlArmGoldenOutcomeTest]).
 *
 * @since Issue #1642 (Goal 9B SP13.5)
 */
@Tag("integration-test")
@DisplayName("Praha 16-train level late-and-bunched control-arm golden (#1642): the same draw and outcome on every run")
class PrahaLevel16LateBunchedControlArmGoldenTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** The draw of a seed as the golden pins it: the bunch (`InOut:trains`, or `none`), the late group, the long-late. */
	data class PinnedDraw(
		val bunch: String,
		val lateTrains: List<Int>,
		val longLateTrain: Int
	)

	/** One golden row: the seed, its draw and its outcome. */
	data class GoldenRun(
		val seed: Long,
		val draw: PinnedDraw,
		val expected: PeakOutcome
	) {
		override fun toString(): String = "late-and-bunched seed $seed"
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("goldenRuns")
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the late-and-bunched control arm run reproduces its golden draw and outcome`(
		golden: GoldenRun,
		@TempDir runsRoot: Path
	) {
		val label = golden.toString()
		val draw = pinned(LateAndBunched(golden.seed).draw())
		val (outcome, snapshot) =
			runPrahaControlArm(
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
				prahaLevel16LateBunchedTraffic(golden.seed),
				HORIZON,
				runsRoot,
				label
			)
		logger.info { "Late-and-bunched control-arm golden run $label: $draw $outcome" }

		assertThat(snapshot.example, name = "$label: example")
			.isEqualTo(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED)
		assertThat(draw, name = "$label: draw").isEqualTo(golden.draw)
		assertThat(outcome, name = label).isEqualTo(golden.expected)
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The horizon of a run (railway-civil-engineer, 2026-12-08); never extended. */
		private const val HORIZON = "7200"

		private val TRAINS = PrahaPeakTimetable.Level.LEVEL_16.trains

		internal fun pinned(draw: LateAndBunched.Draw): PinnedDraw =
			PinnedDraw(
				draw.bunch?.let { "${it.entry}:${it.trainNumbers.joinToString(",")}" } ?: "none",
				draw.lateTrains,
				draw.longLateTrain
			)

		/**
		 * A run that completes the 16 trains of the level naturally, every train by its timetabled InOut except
		 * [classB] class-B wrong outs.
		 */
		private fun complete(
			seed: Long,
			draw: PinnedDraw,
			deviations: Map<Int, String> = emptyMap(),
			classB: Int = 0
		) = GoldenRun(
			seed,
			draw,
			PeakOutcome(
				trainsEntered = TRAINS.size.toLong(),
				trainsExited = TRAINS.size.toLong(),
				ownInOutExits = TRAINS.size.toLong() - classB,
				classABlind = 0,
				classAFallback = 0,
				classB = classB,
				blockTransitions = 2L * TRAINS.size,
				failedReservations = 0,
				endCause = RunEndCause.NATURAL_COMPLETION,
				stationTrackDeviations = deviations.size.toLong(),
				stationTracks = prahaStationTracks(TRAINS, deviations)
			)
		)

		/**
		 * The golden values, one row per seed 0 to 9 (traffic-simulation-expert choice of the seeds: the set of the
		 * level-16 golden, inside its CI budget), recorded on the #1642 branch (base: #1593 head 7e838d81). Every run
		 * completes the 16 trains naturally (no `errorStop`); seed 5 has one class-B wrong out. Never re-recorded
		 * without a traffic-simulation-expert ruling in the PR that changes them.
		 */
		val GOLDEN: List<GoldenRun> =
			listOf(
				complete(
					0,
					PinnedDraw("N-Lib-2:10,23", listOf(4, 8, 13), 3),
					deviations = mapOf(3 to "k6", 23 to "k3")
				),
				complete(
					1,
					PinnedDraw("N-Lib-2:10,23", listOf(3, 8, 9), 6),
					deviations = mapOf(3 to "k6", 23 to "k3")
				),
				complete(
					2,
					PinnedDraw("N-Vys-1:16,3", listOf(12, 13, 23), 1),
					deviations = mapOf(1 to "k6")
				),
				complete(
					3,
					PinnedDraw("N-Lib-2:10,23", listOf(5, 6, 8), 9),
					deviations = mapOf(4 to "k6", 12 to "k8", 23 to "k3")
				),
				complete(
					4,
					PinnedDraw("N-Vys-1:1,16,3", listOf(8, 13, 23), 5),
					deviations = mapOf(5 to "k8")
				),
				complete(
					5,
					PinnedDraw("N-Vys-1:16,3", listOf(9, 13, 23), 4),
					deviations = mapOf(4 to "k6"),
					classB = 1
				),
				complete(
					6,
					PinnedDraw("N-Lib-2:10,23", listOf(4, 5, 9), 16),
					deviations = mapOf(23 to "k3")
				),
				complete(
					7,
					PinnedDraw("S-Vrs-2:4,12", listOf(6, 7, 23), 5),
					deviations = mapOf(2 to "k6", 11 to "k6")
				),
				complete(
					8,
					PinnedDraw("S-Vrs-2:4,12", listOf(1, 16, 18), 13),
					deviations = mapOf(6 to "k5", 9 to "k2", 11 to "k6")
				),
				complete(
					9,
					PinnedDraw("N-Vys-1:1,16", listOf(3, 4, 23), 6),
					deviations = mapOf(2 to "k6", 3 to "k6", 4 to "k6", 16 to "k5")
				)
			)

		@JvmStatic
		fun goldenRuns(): List<GoldenRun> = GOLDEN
	}
}
