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
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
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

internal object ThreeTrainLoopRaceScenario {
	fun run(
		factory: SimulationContextFactory,
		endTime: Long
	): ThreeTrainLoopRaceRunResult {
		val startNs = System.nanoTime()
		val context =
			TestFixtures.loadShuntingXml().use { stream ->
				factory.createContext(stream) as DefaultSimulationContext
			}
		return context.use { ctx ->
			ctx.getInOuts()
			val process = ThreeTrainLoop(ctx, endTime = endTime)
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
}

@Tag("integration-test")
@DisplayName("ThreeTrainLoop — deterministic race test (Goal 1 SP6 #589)")
class ThreeTrainLoopRaceTest : KoinTestBase() {
	private companion object {
		const val END_TIME: Long = 600L
		const val MIN_CONCURRENT_TRAINS: Int = 2
	}

	private val factory: SimulationContextFactory by inject()

	/**
	 * One race run. The 1000-run stress and aggregate-statistics checks are covered by
	 * [ThreeTrainLoopRaceHeavyTest].
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("ThreeTrainLoop run completes cleanly")
	fun eachRunCompletesCleanly() {
		val result = ThreeTrainLoopRaceScenario.run(factory, END_TIME)

		assertThat(result.trainsEntered, name = "trains entered").isEqualTo(3)
		assertThat(result.trainsExited, name = "trains exited").isEqualTo(3)
		assertThat(result.occupiedResources, name = "occupied resources").isZero()
		assertThat(result.maxConcurrentTrains, name = "peak concurrent trains")
			.isGreaterThanOrEqualTo(MIN_CONCURRENT_TRAINS)
	}
}
