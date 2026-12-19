/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.cause
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.prop
import cz.ksimulantenbande.kdisco.Continuous
import cz.ksimulantenbande.kdisco.IntegrationRetryLimitException
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Variable
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.RunEnded
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * A failure in a non-main process ends a real loop's run (Issue #1112), with the default FATAL fault of
 * [FaultInjectionProcessFixture]: under [ShuntingLoop] the async dispatcher driver sees the run stopped, and
 * under [MultiTrainLoop] the run is not classified [RunEndClassification.STALLED]. The run end is delivered
 * while trains still hold blocks. The kernel's integration retry bound (kDisco#85) ends a run with an
 * [EngineRetryBoundException] instead of a crash.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ProcessFailureLoopRunEndTest : KoinTestBase() {
	/** The blocks reserved and not yet released, read at the run end. */
	private class HeldBlocks(
		context: DefaultSimulationContext
	) {
		private val held = mutableSetOf<DynamicTrackBlock>()
		var atRunEnd: Int = -1
			private set

		init {
			context.onBlockEvent { event ->
				when (event) {
					is BlockEvent.BlockReserved -> held += event.block
					is BlockEvent.BlockReleased -> held -= event.block
					else -> Unit
				}
			}
			context.onRunEnded { atRunEnd = held.size }
		}
	}

	@Test
	fun `a FATAL in a non-main process ends a ShuntingLoop run and the driver sees it stopped`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = ShuntingLoop(context, endTime = LONG_END_TIME)
		val fixture = FaultInjectionProcessFixture(failAt = SHUNTING_FAIL_AT)
		// The rule-based dispatcher admits and routes the trains, so they hold blocks when the fault hits.
		wireSynchronousDispatcher(context, loop)
		val dispatcherStep = checkNotNull(loop.controlStepListener) { "wired control step" }
		var activated = false
		loop.controlStepListener =
			ControlStepListener {
				if (!activated) {
					activated = true
					Process.activate(fixture)
				}
				dispatcherStep.onControlStep()
			}
		context.setMainProcess(loop)
		val held = HeldBlocks(context)
		val ended = mutableListOf<RunEnded>()
		context.onRunEnded { ended += it }

		assertFailure { context.run() }
			.isInstanceOf(ProcessFailedException::class)
			.prop(ProcessFailedException::processFailure)
			.prop("time") { it.time }
			.isEqualTo(SHUNTING_FAIL_AT)

		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(SHUNTING_FAIL_AT)
		assertThat(loop.isSimActive(), name = "sim-active flag the async driver polls").isFalse()
		assertThat(ended.map { it.endTimeReached }, name = "run ends delivered").isEqualTo(listOf(false))
		assertThat(held.atRunEnd, name = "blocks still held at the run end").isGreaterThan(0)
		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.classification).isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	@Test
	fun `a FATAL in a non-main process ends a MultiTrainLoop run that is not classified as stalled`() {
		val context = TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = true).tracked()
		val fixture = FaultInjectionProcessFixture(failAt = MULTI_FAIL_AT)
		val loop =
			object : MultiTrainLoop(
				context,
				endTime = MULTI_END_TIME,
				trainSpecs =
					listOf(
						TrainSpec("A", "B", inTime = 0.0, length = TRAIN_LENGTH),
						TrainSpec("A", "B", inTime = 2.0, length = TRAIN_LENGTH)
					),
				maxConcurrentTrains = MAX_TRAINS
			) {
				override suspend fun startAction() {
					super.startAction()
					activate(fixture)
				}
			}
		context.setMainProcess(loop)
		val held = HeldBlocks(context)

		assertFailure { context.run() }.isInstanceOf(ProcessFailedException::class)

		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(MULTI_FAIL_AT)
		assertThat(held.atRunEnd, name = "blocks still held at the run end").isGreaterThan(0)
		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.classification).isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	/** Activated by [MutatingMotion] on every derivative call, far in the future: a state mutation. */
	private class Pinger : Process() {
		override suspend fun actions() {
			// Never runs: the clock does not reach it.
		}
	}

	/**
	 * The kDisco#85 MUTATION restart pattern: every derivative call schedules a process, so every
	 * integration step restarts and the clock never leaves `t = 0`. The kernel gives up at the bound the
	 * test sets through the run harness seam, `RunHarnessSettings.integrationRetryLimit` (Issue #1485).
	 */
	private class MutatingMotion(
		private val x: Variable
	) : Continuous() {
		override fun derivatives() {
			x.rate = 1.0
			Process.activate(Pinger(), delay = FAR_AWAY)
		}
	}

	/** Main process that starts [MutatingMotion] and then holds. */
	private class MutatingMain : LoopProcess() {
		private val x = Variable(0.0)

		override suspend fun startAction() {
			x.start()
			MutatingMotion(x).start()
		}

		override suspend fun iteration() {
			// Nothing to do: the motion keeps the kernel restarting.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	fun `the run harness default keeps the kDisco retry bound`() {
		assertThat(RunHarnessSettings.DEFAULT.integrationRetryLimit, name = "default retry limit").isNull()
		assertThat(loadVyhybnaContext().tracked().runHarnessSettings, name = "a fresh context's harness")
			.isEqualTo(RunHarnessSettings.DEFAULT)
	}

	@Test
	fun `the kernel's integration retry bound ends the run with an EngineRetryBoundException`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		context.setMainProcess(MutatingMain())
		context.runHarnessSettings = RunHarnessSettings(integrationRetryLimit = RETRY_LIMIT)
		val ended = mutableListOf<RunEnded>()
		context.onRunEnded { ended += it }

		assertFailure { context.run() }
			.isInstanceOf(EngineRetryBoundException::class)
			.cause()
			.isNotNull()
			.isInstanceOf(IntegrationRetryLimitException::class)
			.prop(IntegrationRetryLimitException::retries)
			.isEqualTo(RETRY_LIMIT + 1)

		assertThat(ended.size, name = "run ends delivered").isEqualTo(1)
	}

	private companion object {
		const val LONG_END_TIME = 1_000_000L

		/** Trains are on the station then (the run is deterministic): the fault hits while they hold blocks. */
		const val SHUNTING_FAIL_AT = 600.0
		const val MULTI_END_TIME = 400L
		const val MULTI_FAIL_AT = 5.0
		const val TRAIN_LENGTH = 20.0
		const val MAX_TRAINS = 10
		const val FAR_AWAY = 1.0e9

		/** A small bound set through the context's seam, so the test does not depend on kDisco's default. */
		const val RETRY_LIMIT = 1
	}
}
