/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.11 (Issue #1675): the backed wait of late-and-bunched seed 20 on the control arm.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Late-and-bunched seed 20 on the rule-based control arm (Issue #1675): its wait of about 500 s behind train #16 in
 * its 600 s planned dwell was stopped at 180 s on #1642 (`TERMINATED_EARLY` at 1324 s, 2 of 16 exited). With the stall
 * deferral that wait is backed and the run passes its old stop. Measured on this leaf: a later wait of train #13 at
 * `S_4_12` behind train #11, which then needs `N-Vys-1` that #13 holds (the head-on of seed 13, class b), loses its
 * backing when #11's dwell ends and ends the run at a re-check, naming the cycle; that later stop is reported on
 * #1447, not fixed here (Issue #1675, "a later wait that stops is reported with its class").
 */
@Tag("integration-test")
@DisplayName("Late-and-bunched seed 20 (#1675): a wait backed by a planned dwell passes the old 180 s stop")
class PrahaLateBunchedBackedWaitControlArmTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `seed 20 passes its old stop`(
		@TempDir runsRoot: Path
	) {
		val (outcome, snapshot) =
			runPrahaControlArm(
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
				prahaLevel16LateBunchedTraffic(SEED),
				HORIZON,
				runsRoot,
				"late-and-bunched seed $SEED"
			)

		assertThat(outcome.trainsExited, name = "trains exited, 2 at the old stop").isGreaterThan(OLD_EXITED)
		assertThat(checkNotNull(snapshot.railwayOutcome.endTime), name = "end second").isGreaterThan(OLD_STOP_SECOND)
	}

	private companion object {
		const val SEED = 20L
		const val HORIZON = "7200"

		/** The #1642 measurement of seed 20 (PR #1671): stopped at 1324 s with 2 trains exited. */
		const val OLD_STOP_SECOND = 1324.0
		const val OLD_EXITED = 2L
	}
}
