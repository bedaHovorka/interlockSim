/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The mirror case of #1549 (Issue #1586): a process fails first ([FaultInjectionProcessFixture], #1451) and the user
 * stops after; the failure was the run's first end cause, so the run is [RunEndCause.PROCESS_FAILED]. Deterministic:
 * the runner is started directly (no monitor thread, so no STOPPED yet) and the Stop comes after its thread ended.
 */
@DisplayName("A user Stop after a process failure keeps the run PROCESS_FAILED (#1586)")
class UserStopAfterProcessFailureTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** Main process: starts [fault] and then holds one time unit per step until the fault ends the run. */
	private class FaultStartingMainProcess(
		private val fault: FaultInjectionProcessFixture
	) : LoopProcess() {
		override suspend fun startAction() {
			activate(fault)
		}

		override suspend fun iteration() {
			// Nothing to do: the fault ends the run.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the process fails first, the user stops after - PROCESS_FAILED`() {
		val context =
			createExampleContextFromMap(
				get<ExampleRegistry>().examples,
				get<SimulationContextFactory>(),
				ExampleNames.MULTI_TRAIN_LOOP,
				END_TIME
			)
		context.setMainProcess(FaultStartingMainProcess(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "T-fault")))
		val runner = SimulationRunner(context)
		val controller = SimulationController()
		controller.runner = runner // internal setter seam (Issue #1331): no monitor thread is launched
		try {
			runner.start()
			awaitTrueWithin("the runner's thread did not end", RUN_END_BOUND_MILLIS) { !runner.isRunning() }

			controller.stop()

			val end = runner.runEnd.value
			assertThat(end?.failure).isNotNull().isInstanceOf(ProcessFailedException::class)
			assertThat(end?.failure).isSameInstanceAs(context.runEnd.value?.failure)
			assertThat(RunFailureEnd.guiRunEndCause(end)).isEqualTo(RunEndCause.PROCESS_FAILED)
		} finally {
			context.close()
		}
	}

	private companion object {
		const val END_TIME = "600"
		const val FAIL_AT = 5.0
		const val RUN_END_BOUND_MILLIS = 30_000L
	}
}
