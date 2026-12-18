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
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.RunFatalCapture
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.exceptions.Severity
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

/**
 * The GUI run binds its FATAL capture on its own simulation thread (Issue #1625, ruling D1 of 2026-12-15): a process
 * FATAL of the run is counted, a FATAL the test thread (standing in for the EDT, where the capture is started) logs is
 * not.
 */
@DisplayName("A GUI run counts the FATALs of its simulation thread, not of other threads (#1625)")
class SimulationRunnerFatalCaptureTest : KoinTestBase() {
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
	fun `the simulation thread's FATAL is counted, the starting thread's is not`() {
		val context =
			createExampleContextFromMap(
				get<ExampleRegistry>().examples,
				get<SimulationContextFactory>(),
				ExampleNames.MULTI_TRAIN_LOOP,
				END_TIME
			)
		context.setMainProcess(FaultStartingMainProcess(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "T-fault")))
		val runner = SimulationRunner(context)
		try {
			runner.start()
			logger.error(fatal("from the starting thread")) { "a FATAL outside the run's threads" }
			while (runner.isRunning()) Thread.sleep(POLL_MILLIS)

			val capture = checkNotNull(RunFatalCapture.of(context.scope))
			val counted = checkNotNull(capture.snapshot().count)
			repeat(OUTSIDE_FATALS) { logger.error(fatal("after the run, outside it")) { "another outside FATAL" } }

			assertThat(counted, name = "the run's process FATAL").isGreaterThanOrEqualTo(1L)
			assertThat(capture.snapshot().count, name = "unchanged by the outside FATALs").isEqualTo(counted)
			assertThat(capture.snapshot().firstMessage, name = "first FATAL").isNotNull().contains("T-fault")
		} finally {
			context.close()
		}
	}

	private fun fatal(message: String): SimulationException = SimulationException(Severity.FATAL, message, null, null)

	private companion object {
		const val END_TIME = "600"
		const val FAIL_AT = 5.0
		const val POLL_MILLIS = 5L
		const val OUTSIDE_FATALS = 3
	}
}
