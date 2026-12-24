/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 1 SP5: Two-train concurrency validation (Issue #587).
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isZero
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext.ReportType
import cz.vutbr.fit.interlockSim.objects.core.ContextPropertyChangeListener
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The scenarios shared by [TwoTrainConcurrencyTest] (one run each) and [TwoTrainConcurrencyHeavyTest]
 * (50 runs each). Every call builds a fresh linear-with-semaphore context and closes it.
 */
internal object TwoTrainConcurrencyScenarios {
	private data class LogEntry(
		val type: ReportType,
		val message: String
	)

	private fun newLinearContext(): DefaultSimulationContext {
		val context = TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = false)
		context.getInOuts()
		return context
	}

	private fun twoTrainProcess(
		ctx: DefaultSimulationContext,
		secondTrainInTime: Double = 1.0
	): MultiTrainLoop =
		MultiTrainLoop(
			ctx,
			endTime = 600L,
			trainSpecs =
				listOf(
					MultiTrainLoop.TrainSpec(inName = "A", outName = "B", inTime = 0.0, length = 20.0),
					MultiTrainLoop.TrainSpec(inName = "A", outName = "B", inTime = secondTrainInTime, length = 20.0)
				),
			maxConcurrentTrains = 10
		)

	private fun assertBothTrainsComplete(process: MultiTrainLoop) {
		assertThat(process.getTrainsEntered()).isEqualTo(2)
		assertThat(process.getTrainsExited()).isEqualTo(2)
		assertThat(process.getOccupiedResourceCount()).isZero()
	}

	/**
	 * Acceptance criteria:
	 * - Both trains enter and exit.
	 * - No occupied resources (kDisco Resource tokens) remain after the run.
	 * - The run completes within the caller's timeout, so there is no deadlock.
	 */
	fun bothTrainsCompleteWithoutDeadlock() {
		newLinearContext().use { ctx ->
			val process = twoTrainProcess(ctx)
			ctx.setMainProcess(process)
			ctx.run()
			assertBothTrainsComplete(process)
		}
	}

	/**
	 * Acceptance criteria:
	 * - Every TRAIN_APPROVED message (route announcement) appears in the log before the
	 *   corresponding "ends" message for the same train.
	 * - Two trains approved and two trains ended, in a consistent order.
	 */
	fun trainApprovedPrecedesEndsForEachTrain() {
		newLinearContext().use { ctx ->
			val log = mutableListOf<LogEntry>()
			ctx.addPropertyChangeListener(
				ContextPropertyChangeListener { event ->
					when (event.propertyName) {
						ReportType.TRAIN_APPROVED.name ->
							log.add(LogEntry(ReportType.TRAIN_APPROVED, event.newValue?.toString() ?: ""))
						ReportType.TRAIN_EVENTS.name ->
							log.add(LogEntry(ReportType.TRAIN_EVENTS, event.newValue?.toString() ?: ""))
					}
				}
			)

			val process = twoTrainProcess(ctx)
			ctx.setMainProcess(process)
			ctx.run()

			val approvedEntries = log.filter { it.type == ReportType.TRAIN_APPROVED }
			val endsEntries = log.filter { it.type == ReportType.TRAIN_EVENTS && it.message.contains("ends") }
			assertThat(approvedEntries.size).isEqualTo(2)
			assertThat(endsEntries.size).isEqualTo(2)

			// Trains may run sequentially, so a global ordering across both trains is not required.
			//
			// Train names come from a process-global counter that is never reset (Train.countValue),
			// so by the time this test runs the numbers may be multi-digit. Names must therefore be
			// compared as extracted whole tokens: a substring test would match "Train #1" inside
			// "Train #12". Likewise, positions must come from withIndex() rather than List.indexOf(),
			// which returns the first *equal* LogEntry rather than this one.
			val trainNameRegex = Regex("""Train #\d+""")

			fun LogEntry.trainName(): String? = trainNameRegex.find(message)?.value
			val indexOfEntry: (LogEntry) -> Int = { target ->
				log.withIndex().first { (_, entry) -> entry === target }.index
			}

			for (approvalEntry in approvedEntries) {
				val trainName = approvalEntry.trainName() ?: continue
				val approvalIdx = indexOfEntry(approvalEntry)
				val endsEntry = endsEntries.firstOrNull { it.trainName() == trainName }
				requireNotNull(endsEntry) { "No 'ends' event found for $trainName" }
				assertThat(indexOfEntry(endsEntry)).isGreaterThan(approvalIdx)
			}
		}
	}

	/**
	 * Acceptance criteria:
	 * - Both trains are injected at inTime = 0.0 (simultaneous arrival).
	 * - Both complete, no exception is thrown and no resources leak.
	 *
	 * This exercises the scheduler tie-breaking path where two activations land in the same
	 * kDisco event slot.
	 */
	fun sameStepArrivalNoException() {
		newLinearContext().use { ctx ->
			val process = twoTrainProcess(ctx, secondTrainInTime = 0.0)
			ctx.setMainProcess(process)
			ctx.run()
			assertBothTrainsComplete(process)
		}
	}
}

@Tag("integration-test")
@DisplayName("TwoTrainConcurrencyTest — Goal 1 SP5 (#587)")
class TwoTrainConcurrencyTest : KoinTestBase() {
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Both trains complete without deadlock")
	fun bothTrainsCompleteWithoutDeadlock() = TwoTrainConcurrencyScenarios.bothTrainsCompleteWithoutDeadlock()

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("TRAIN_APPROVED precedes ends for each train")
	fun trainApprovedPrecedesEndsForEachTrain() = TwoTrainConcurrencyScenarios.trainApprovedPrecedesEndsForEachTrain()

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Same-step arrival (inTime=0.0 for both) completes without exception")
	fun sameStepArrivalNoException() = TwoTrainConcurrencyScenarios.sameStepArrivalNoException()
}

@Tag("heavy-test")
@DisplayName("TwoTrainConcurrencyTest — 50-run stress suite")
class TwoTrainConcurrencyHeavyTest : KoinTestBase() {
	@RepeatedTest(50)
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Both trains complete without deadlock")
	fun bothTrainsCompleteWithoutDeadlock() = TwoTrainConcurrencyScenarios.bothTrainsCompleteWithoutDeadlock()

	@RepeatedTest(50)
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("TRAIN_APPROVED precedes ends for each train")
	fun trainApprovedPrecedesEndsForEachTrain() = TwoTrainConcurrencyScenarios.trainApprovedPrecedesEndsForEachTrain()

	@RepeatedTest(50)
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("Same-step arrival (inTime=0.0 for both) completes without exception")
	fun sameStepArrivalNoException() = TwoTrainConcurrencyScenarios.sameStepArrivalNoException()
}
