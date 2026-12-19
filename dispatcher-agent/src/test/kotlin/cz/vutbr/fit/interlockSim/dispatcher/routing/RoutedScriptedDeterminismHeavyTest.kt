/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1620): the P10 determinism gate on the routed pipeline, 1000 runs.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.RepetitionInfo
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The heavy variant of [RoutedScriptedDeterminismTest] (Issue #1620, moved from
 * `RuleBasedDispatcherDeterminismHeavyTest`): the same run and the same checks, 1000 times (the `heavy-test`
 * repetition cap). Manual-only, like every heavy test: `./gradlew :dispatcher-agent:heavyTest`.
 *
 * @see RoutedScriptedDeterminismTest
 * @since Issue #1620 (Goal 9B SP6.6)
 */
@Tag("heavy-test")
@DisplayName("P10 determinism gate: 1000 scripted vyhybna.xml runs through the routed pipeline (#1620)")
class RoutedScriptedDeterminismHeavyTest : DispatcherKoinTestBase() {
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
		const val RUNS = 1000

		@Volatile
		var baseline: RoutedScriptedDeterminismRunner.RunResult? = null
	}
}
