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
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.prop
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.exceptions.MainProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.RunEnded
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.buildMinimalSimulation
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test

/**
 * A failure in ANY simulation process ends the run (Issue #1112), on every target: `linuxX64Test` runs this
 * class natively, with the default FATAL fault of [FaultInjectionProcessFixture]. Before #1112 kDisco handed
 * the failure to the thread's uncaught-exception handler (on Kotlin/Native that ends the whole test process)
 * and the run went on without the failed process.
 *
 * The context records the failure through kDisco's `onProcessFailure`, stops the kernel in the failing
 * process's own turn, delivers the run end and then throws a [ProcessFailedException] from `run()`.
 */
class ProcessFailureRunEndTest : CommonKoinTestBase() {
	/** A process that ticks once per simulated time unit: shows whether the run went on after the fault. */
	private class Witness : Process() {
		var lastTick: Double = -1.0

		override suspend fun actions() {
			while (true) {
				hold(1.0)
				lastTick = time()
			}
		}
	}

	/** A non-main process that asks for a graceful stop at [stopAt] and then throws in the same turn. */
	private class StopThenFail(
		private val context: DefaultSimulationContext,
		private val stopAt: Double
	) : Process() {
		override suspend fun actions() {
			hold(stopAt)
			context.stop()
			throw IllegalStateException("failure after the stop request, injected by the test")
		}
	}

	/** Main process: starts [others], then holds one time unit per step and stops the run at [END_TIME]. */
	private class Scenario(
		private val context: DefaultSimulationContext,
		private val others: List<Process>
	) : LoopProcess() {
		override suspend fun startAction() {
			others.forEach { activate(it) }
		}

		override suspend fun iteration() {
			// Nothing to do: the work is in the other processes.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
			if (time() >= END_TIME) context.stop()
		}
	}

	private fun contextWith(vararg others: Process): DefaultSimulationContext =
		buildMinimalSimulation().tracked().also { it.setMainProcess(Scenario(it, others.toList())) }

	@Test
	fun `a FATAL in a non-main process ends the run at the failure time with a ProcessFailedException`() {
		val fixture = FaultInjectionProcessFixture(failAt = FAIL_AT, name = "injected-fault")
		val witness = Witness()
		val context = contextWith(fixture, witness)
		val ended = mutableListOf<RunEnded>()
		context.onRunEnded { ended += it }

		val thrown = assertFailure { context.run() }.isInstanceOf(ProcessFailedException::class)

		thrown.cause().isNotNull().isSameInstanceAs(fixture.throwable)
		thrown.transform { it is MainProcessFailedException }.isFalse()
		thrown.prop(ProcessFailedException::processFailure).isEqualTo(
			ProcessFailure(
				processName = fixture.toString(),
				exceptionType = "SimulationException",
				message = "Fault injected into process injected-fault",
				time = FAIL_AT
			)
		)
		// The kernel stopped in the failing process's turn: the clock never left the failure time.
		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(FAIL_AT)
		assertThat(witness.lastTick, name = "witness's last tick").isLessThanOrEqualTo(FAIL_AT)
		// The run end is still delivered, so the run record exists; the run did not reach its end time.
		assertThat(ended.map { it.endTimeReached }, name = "run ends delivered").isEqualTo(listOf(false))
	}

	@Test
	fun `a CancellationException in a process is process control and does not fail the run`() {
		val fixture =
			FaultInjectionProcessFixture(failAt = FAIL_AT, throwable = CancellationException("cancel by the test"))
		val context = contextWith(fixture)

		// Returns normally: the run goes on to the main process's own stop.
		context.run()

		assertThat(fixture.thrownAtTime, name = "cancellation time").isEqualTo(FAIL_AT)
		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(END_TIME)
	}

	@Test
	fun `a failure after a graceful stop was requested does not fail the run`() {
		val context = buildMinimalSimulation().tracked()
		context.setMainProcess(Scenario(context, listOf(StopThenFail(context, FAIL_AT))))

		// Returns normally: the failure is a consequence of the stop that was asked for.
		context.run()

		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(FAIL_AT)
	}

	private companion object {
		const val FAIL_AT = 4.0
		const val END_TIME = 10.0
	}
}
