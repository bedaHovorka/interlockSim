/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1620): the P10 determinism gate on the routed pipeline, 10 runs.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.RepetitionInfo
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The P10 determinism gate (Issue #1620, moved from `RuleBasedDispatcherDeterminismTest`): 10 consecutive runs of the
 * #1479 scripted source on `vyhybna.xml` through the production routed pipeline in lock-step
 * ([RoutedScriptedDeterminismRunner]). Every run writes the same command stream into its run JSON, byte for byte, and
 * the same railway figures. Repetition 1 is the baseline, its railway figures pinned (5 trains in and out, the
 * station capacity of 2 at most, 10 block transitions, no conflict, natural completion).
 *
 * @see RoutedScriptedDeterminismHeavyTest the 1000-run variant
 * @since Issue #1620 (Goal 9B SP6.6)
 */
@Tag("integration-test")
@DisplayName("P10 determinism gate: 10 scripted vyhybna.xml runs through the routed pipeline (#1620)")
class RoutedScriptedDeterminismTest : DispatcherKoinTestBase() {
	private val runner = RoutedScriptedDeterminismRunner()

	@RepeatedTest(RUNS)
	@Timeout(60, unit = TimeUnit.SECONDS)
	fun `a scripted routed run writes the baseline's command stream and railway figures`(
		info: RepetitionInfo,
		@TempDir dir: Path
	) {
		val result = runner.executeRun(dir)

		baseline = assertSameAsBaseline(info.currentRepetition, result, baseline)
	}

	private companion object {
		const val RUNS = 10

		@Volatile
		var baseline: RoutedScriptedDeterminismRunner.RunResult? = null
	}
}

/**
 * Checks [result] of repetition [repetition] against [baseline] (taken from repetition 1, whose railway figures are
 * pinned by [assertBaselineRailway], in which no act is credited to `RULE_BASED` and the run JSON is a clean run by
 * [CleanRunRule]) and returns the baseline to keep.
 */
internal fun assertSameAsBaseline(
	repetition: Int,
	result: RoutedScriptedDeterminismRunner.RunResult,
	baseline: RoutedScriptedDeterminismRunner.RunResult?
): RoutedScriptedDeterminismRunner.RunResult {
	if (repetition == 1) {
		assertBaselineRailway(result)
		// Thread 1 of #1700: the scripted twin of the LLM arm credits its commands to LLM, never to RULE_BASED.
		assertThat(
			result.snapshot.actionsByAuthor[ActionAuthor.RULE_BASED.name] ?: 0L,
			name = "baseline RULE_BASED acts"
		).isEqualTo(0L)
		assertThat(CleanRunRule.violations(result.snapshot), name = "baseline clean-run violations").isEmpty()
		return result
	}
	val first = checkNotNull(baseline) { "Repetition 1 sets the baseline" }
	assertThat(result.commandStream, name = "run $repetition command stream").isEqualTo(first.commandStream)
	assertThat(result.railway, name = "run $repetition railway figures").isEqualTo(first.railway)
	return first
}

/**
 * Pins the baseline's railway figures (thread 2 of #1700): the retired P10 gate held every run to the station's
 * capacity, [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS], and to at most two conflicts; the routed run of the
 * gate has none, so a baseline that drifts is caught here and not taken as the reference of the later runs.
 */
private fun assertBaselineRailway(result: RoutedScriptedDeterminismRunner.RunResult) {
	val railway = result.railway
	assertThat(result.snapshot.endCause, name = "baseline end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
	assertThat(railway.trainsEntered, name = "baseline trains entered").isEqualTo(BASELINE_TRAINS)
	assertThat(railway.trainsExited, name = "baseline trains exited").isEqualTo(BASELINE_TRAINS)
	assertThat(railway.maxConcurrentTrains, name = "baseline max concurrent trains")
		.isEqualTo(RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS.toLong())
	assertThat(railway.blockTransitions, name = "baseline block transitions").isEqualTo(BASELINE_BLOCK_TRANSITIONS)
	assertThat(railway.conflicts, name = "baseline conflicts").isEqualTo(0L)
}

/** The trains that enter, and exit, in the baseline run. */
private const val BASELINE_TRAINS = 5L

/** The block transitions of the baseline run. */
private const val BASELINE_BLOCK_TRANSITIONS = 10L
