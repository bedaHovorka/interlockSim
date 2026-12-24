/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 1 SP6: deterministic race test for three-train scenario (Issue #589).
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isZero
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.inject
import java.util.concurrent.TimeUnit

internal data class ThreeTrainLoopRaceRunResult(
	val wallMs: Long,
	val trainsEntered: Int,
	val trainsExited: Int,
	val maxConcurrentTrains: Int,
	val occupiedResources: Int
)

/** The race run and its acceptance checks, shared by [ThreeTrainLoopRaceTest] and [ThreeTrainLoopRaceHeavyTest]. */
internal object ThreeTrainLoopRaceScenario {
	private const val END_TIME: Long = 600L

	/** Minimum observed peak concurrency to confirm trains actually contended. */
	private const val MIN_CONCURRENT_TRAINS: Int = 2

	fun run(factory: SimulationContextFactory): ThreeTrainLoopRaceRunResult {
		val startNs = System.nanoTime()
		return TestFixtures.loadShuntingSimulationContext(factory, warmUpDynamicWrappers = true).use { ctx ->
			val process = ThreeTrainLoop(ctx, endTime = END_TIME)
			ctx.setMainProcess(process)
			ctx.run()
			ThreeTrainLoopRaceRunResult(
				wallMs = (System.nanoTime() - startNs) / 1_000_000,
				trainsEntered = process.getTrainsEntered(),
				trainsExited = process.getTrainsExited(),
				maxConcurrentTrains = process.getMaxConcurrentTrains(),
				occupiedResources = process.getOccupiedResourceCount()
			)
		}
	}

	/** All 3 trains enter and exit, no kDisco Resource token stays occupied, and the trains contended. */
	fun assertCompletedCleanly(result: ThreeTrainLoopRaceRunResult) {
		assertThat(result.trainsEntered, name = "trains entered").isEqualTo(3)
		assertThat(result.trainsExited, name = "trains exited").isEqualTo(3)
		assertThat(result.occupiedResources, name = "occupied resources").isZero()
		assertThat(result.maxConcurrentTrains, name = "peak concurrent trains")
			.isGreaterThanOrEqualTo(MIN_CONCURRENT_TRAINS)
	}
}

@Tag("integration-test")
@DisplayName("ThreeTrainLoop — deterministic race test (Goal 1 SP6 #589)")
class ThreeTrainLoopRaceTest : KoinTestBase() {
	private val factory: SimulationContextFactory by inject()

	/**
	 * One race run. The 1000-run stress and aggregate-statistics checks are covered by
	 * [ThreeTrainLoopRaceHeavyTest].
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("ThreeTrainLoop run completes cleanly")
	fun eachRunCompletesCleanly() {
		val result = ThreeTrainLoopRaceScenario.run(factory)
		ThreeTrainLoopRaceScenario.assertCompletedCleanly(result)
	}
}
