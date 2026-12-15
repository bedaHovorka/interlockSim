/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.4 (Issue #1643): the CI golden of the control arm on the 16-train level.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.PrahaPeakControlArmGoldenTest.GoldenRun
import cz.vutbr.fit.interlockSim.PrahaPeakControlArmGoldenTest.PeakOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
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
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The railway outcome of the rule-based control arm on the 16-train level of the Praha peak timetable, pinned per run
 * (Issue #1643, Goal 9B SP13.4), in the shape of the peak golden [PrahaPeakControlArmGoldenTest]: trains entered and
 * exited, exits by the timetabled InOut, the wrong-out classes, `blockTransitions`, the failed reservations, the end
 * cause, and the station track each timetable train stood on with the count of deviations.
 *
 * Each run is the `prahaHlavniNadraziLevel16` wiring ([ExampleRegistry.ruleBasedAgentShuntingLoopExample] on the
 * Station variant with [prahaLevel16Traffic]) to the peak horizon of [LEVEL_HORIZON] s (#1591; the last planned
 * departure of the level is train 23 at minute 70, as for the peak), as
 * `java -jar interlockSim.jar example prahaHlavniNadraziLevel16 5400 <seed>` runs it for a seed of the normal range.
 *
 * Since the owner decision of 2026-12-12 (R12) this level is the thinner timetable and the exit level of #1593 and
 * #1448: the `ExitPassBars` entry of `prahaHlavniNadraziLevel16` is measured on these runs.
 *
 * CI budget: one level run takes about 3 s of wall time; the class runs [GOLDEN] (11 rows) in under a minute and must
 * stay under 2 min of the 45 min CI job. Seeds beyond it belong to the `heavy-test` measurement
 * (`PrahaPeakControlArmMeasurementTest`, seeds 0 to 29).
 *
 * **Rule: the golden values are never re-recorded without a traffic-simulation-expert ruling in the PR that changes
 * them** (as for [ControlArmGoldenOutcomeTest]).
 *
 * @since Issue #1643 (Goal 9B SP13.4)
 */
@Tag("integration-test")
@DisplayName("Praha 16-train level control-arm golden (#1643): the rule-based arm moves the same trains on every run")
class PrahaLevel16ControlArmGoldenTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@ParameterizedTest(name = "{0}")
	@MethodSource("goldenRuns")
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the level-16 control arm run reproduces its golden outcome`(
		golden: GoldenRun,
		@TempDir runsRoot: Path
	) {
		val disturbance = golden.seed?.let { ArrivalDisturbance.Normal(it) } ?: ArrivalDisturbance.None
		val (outcome, snapshot) =
			runPrahaControlArm(
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
				prahaLevel16Traffic(golden.seed ?: 0L, disturbance),
				LEVEL_HORIZON,
				runsRoot,
				golden.label
			)
		logger.info { "Level-16 control-arm golden run ${golden.label}: $outcome" }

		assertThat(snapshot.example, name = "${golden.label}: example")
			.isEqualTo(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16)
		assertThat(outcome, name = golden.label).isEqualTo(golden.expected)
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The horizon of a level run: the peak horizon (#1591; railway-civil-engineer ruling, 2026-12-08). */
		private const val LEVEL_HORIZON = "5400"

		private val TRAINS = PrahaPeakTimetable.Level.LEVEL_16.trains

		/** A run that completes the 16 trains of the level naturally, every train by its timetabled InOut. */
		private fun complete(
			seed: Long?,
			deviations: Map<Int, String> = emptyMap()
		) = GoldenRun(
			seed,
			PeakOutcome(
				trainsEntered = TRAINS.size.toLong(),
				trainsExited = TRAINS.size.toLong(),
				ownInOutExits = TRAINS.size.toLong(),
				classABlind = 0,
				classAFallback = 0,
				classB = 0,
				blockTransitions = 2L * TRAINS.size,
				failedReservations = 0,
				endCause = RunEndCause.NATURAL_COMPLETION,
				stationTrackDeviations = deviations.size.toLong(),
				stationTracks = prahaStationTracks(TRAINS, deviations)
			)
		)

		/**
		 * The golden values, one row per run: no disturbance and the seeds 0 to 9 of the normal range, recorded on the
		 * PR #1667 pre-rebase tip bfa322b6 (PR #1660 head f63c6b4b with the #1643 level; traffic-simulation-expert
		 * choice of the seeds: the set of the
		 * peak golden, inside its CI budget). Every run completes the 16 trains naturally; the 31-run measurement
		 * (no disturbance + seeds 0-29) has no 180 s error stop. Never re-recorded without a traffic-simulation-expert
		 * ruling in the PR that changes them.
		 */
		val GOLDEN: List<GoldenRun> =
			listOf(
				complete(seed = null),
				complete(seed = 0),
				complete(seed = 1),
				complete(seed = 2),
				complete(seed = 3, deviations = mapOf(4 to "k6")),
				complete(seed = 4),
				complete(seed = 5),
				complete(seed = 6),
				complete(seed = 7, deviations = mapOf(2 to "k6", 3 to "k6")),
				complete(seed = 8),
				complete(seed = 9)
			)

		@JvmStatic
		fun goldenRuns(): List<GoldenRun> = GOLDEN
	}
}
