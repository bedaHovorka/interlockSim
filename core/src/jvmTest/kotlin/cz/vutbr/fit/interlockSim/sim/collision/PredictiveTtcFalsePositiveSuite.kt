/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 3 SP7: Predictive TTC false-positive validation suite (Issue #617).
 */
package cz.vutbr.fit.interlockSim.sim.collision

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * False-positive validation suite for Goal 3 SP4 predictive time-to-collision detection (#614, #617).
 *
 * Repetition stress runs are in [PredictiveTtcFalsePositiveHeavyTest]; these integration tests run
 * each safe scenario once.
 *
 * @since Issue #617 (Goal 3 SP7)
 */
internal object PredictiveTtcScenarios {
	private fun newContext(): DefaultSimulationContext =
		TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = false)

	fun safeSequentialTwoTrainRunEmitsZeroPredictiveCollisionWarnings() {
		newContext().use { ctx ->
			val predictiveWarningCount = AtomicInteger(0)
			ctx.getCollisionServices().onCollisionWarning { warning ->
				if (warning is CollisionWarning.PredictiveCollision) {
					predictiveWarningCount.incrementAndGet()
				}
			}

			val process =
				MultiTrainLoop(
					ctx,
					endTime = 400L,
					trainSpecs =
						listOf(
							MultiTrainLoop.TrainSpec("A", "B", inTime = 0.0, length = 20.0),
							MultiTrainLoop.TrainSpec("A", "B", inTime = 200.0, length = 20.0)
						),
					maxConcurrentTrains = 10
				)

			val detectionService =
				ctx.getCollisionServices().getCollisionDetectionService() as DefaultCollisionDetectionService
			detectionService.registerTrainSnapshotProvider(process::getTrainSnapshot)
			detectionService.autoPauseOnCritical = false

			ctx.setMainProcess(process)
			ctx.run()

			assertThat(predictiveWarningCount.get()).isEqualTo(0)
		}
	}

	fun safeSingleTrainRunEmitsZeroPredictiveCollisionWarnings() {
		newContext().use { ctx ->
			val allWarnings = mutableListOf<CollisionWarning>()
			ctx.getCollisionServices().onCollisionWarning { warning -> allWarnings.add(warning) }

			val process =
				MultiTrainLoop(
					ctx,
					endTime = 200L,
					trainSpecs = listOf(MultiTrainLoop.TrainSpec("A", "B", inTime = 0.0, length = 20.0)),
					maxConcurrentTrains = 10
				)

			val detectionService =
				ctx.getCollisionServices().getCollisionDetectionService() as DefaultCollisionDetectionService
			detectionService.registerTrainSnapshotProvider(process::getTrainSnapshot)
			detectionService.autoPauseOnCritical = false

			ctx.setMainProcess(process)
			ctx.run()

			assertThat(allWarnings.filterIsInstance<CollisionWarning.PredictiveCollision>()).isEmpty()
		}
	}
}

@Tag("integration-test")
@DisplayName("Predictive TTC false-positive suite — Goal 3 SP7 (#617)")
class PredictiveTtcFalsePositiveSuite : KoinTestBase() {
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Safe sequential two-train run emits zero PredictiveCollision warnings")
	fun safeSequentialTwoTrainRun_emitsZeroPredictiveCollisionWarnings() =
		PredictiveTtcScenarios.safeSequentialTwoTrainRunEmitsZeroPredictiveCollisionWarnings()

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Safe single-train run emits zero PredictiveCollision warnings")
	fun safeSingleTrainRun_emitsZeroPredictiveCollisionWarnings() =
		PredictiveTtcScenarios.safeSingleTrainRunEmitsZeroPredictiveCollisionWarnings()
}

@Tag("heavy-test")
@DisplayName("Predictive TTC false-positive suite — 50-run stress tests")
class PredictiveTtcFalsePositiveHeavyTest : KoinTestBase() {
	@RepeatedTest(50)
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Safe sequential two-train run emits zero PredictiveCollision warnings")
	fun safeSequentialTwoTrainRun_emitsZeroPredictiveCollisionWarnings() =
		PredictiveTtcScenarios.safeSequentialTwoTrainRunEmitsZeroPredictiveCollisionWarnings()

	@RepeatedTest(50)
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Safe single-train run emits zero PredictiveCollision warnings")
	fun safeSingleTrainRun_emitsZeroPredictiveCollisionWarnings() =
		PredictiveTtcScenarios.safeSingleTrainRunEmitsZeroPredictiveCollisionWarnings()
}
