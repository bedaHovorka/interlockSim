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
 * The safe scenarios shared by [PredictiveTtcFalsePositiveSuite] (one run each) and
 * [PredictiveTtcFalsePositiveHeavyTest] (50 runs each).
 */
internal object PredictiveTtcScenarios {
	private fun newContext(): DefaultSimulationContext =
		TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = false)

	/**
	 * Train 1 travels A→B from t=0 and train 2 starts at t=200, after train 1 has long exited. The
	 * TTC algorithm evaluates train pairs that share a reserved block; these trains never share one,
	 * so a warning here is a false positive.
	 */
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

	/** One train is never compared with itself: TTC needs a (leading, trailing) pair. The baseline case. */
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

/**
 * False-positive validation suite for the Goal 3 SP4 predictive time-to-collision
 * (TTC) detection rule (#614, #617).
 *
 * ## Motivation
 *
 * The TTC algorithm emits [CollisionWarning.PredictiveCollision] when the estimated
 * time before a trailing train collides with the leading train falls below
 * [DefaultCollisionDetectionService.minTimeToCollisionSeconds] (default 30 s).
 * It is strictly an **advisory** — it must not fire on safe (non-colliding)
 * multi-train choreography.
 *
 * ## Method
 *
 * Each test runs one [MultiTrainLoop] scenario of [PredictiveTtcScenarios] where:
 * - Trains never share a reserved block.
 * - The [DefaultCollisionDetectionService] snapshot provider is registered so the
 *   TTC evaluation path is actively exercised.
 * - The test asserts zero [CollisionWarning.PredictiveCollision] warnings.
 *
 * The measured false-positive rate of < 1 % in safe scenarios (the SP7 acceptance
 * criterion) needs 50 runs with zero failures: [PredictiveTtcFalsePositiveHeavyTest].
 *
 * ## Note on class name
 *
 * The companion unit test [PredictiveTtcTest] (in `commonTest`) drives
 * [DefaultCollisionDetectionService.handleBlockEvent] directly with synthetic
 * [cz.vutbr.fit.interlockSim.context.navigation.BlockEvent]s. This class provides
 * the JVM-only full-simulation counterpart.
 *
 * @since Issue #617 (Goal 3 SP7)
 */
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
