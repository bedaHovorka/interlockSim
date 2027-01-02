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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.buildMinimalSimulation
import kotlin.test.Test

/**
 * The one end cause of a run, as [DefaultSimulationContext] records it (Issue #1586, closing #1549): its writers on
 * the simulation thread (the process failure, the run watchdog, the context's own graceful stop, the return of
 * `run()`) and the first-writer-wins rule against a user stop. Runs on every target (`linuxX64Test` too).
 */
class HostRunEndContextTest : CommonKoinTestBase() {
	/** A non-main process that ends the run by the run watchdog at [at] and then throws in the same turn. */
	private class WatchdogThenFail(
		private val context: DefaultSimulationContext,
		private val at: Double
	) : Process() {
		override suspend fun actions() {
			hold(at)
			context.endRunByWatchdog(WatchdogStopCause.DISPATCHER_IDLE)
			throw IllegalStateException("failure after the watchdog stop, injected by the test")
		}
	}

	/** A non-main process that stops the run with [error] at [at] (Issue #1724). */
	private class ErrorStopAt(
		private val context: DefaultSimulationContext,
		private val at: Double,
		private val error: Throwable = IllegalStateException("error stop injected by the test")
	) : Process() {
		override suspend fun actions() {
			hold(at)
			context.errorStop(error)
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

	/** The failure that a run records when a process of it calls `errorStop([error])`. */
	private fun recordedFailureOfErrorStop(error: Throwable): SimulationException? {
		val context = buildMinimalSimulation().tracked()
		context.setMainProcess(Scenario(context, listOf(ErrorStopAt(context, ERROR_STOP_AT, error))))

		context.run()

		return context.runEnd.value?.failure
	}

	@Test
	fun `a run that ends on its own records no user stop and no failure`() {
		val context = contextWith()

		context.run()

		val end = assertThat(context.runEnd.value).isNotNull()
		end.transform { it.stoppedByUser }.isFalse()
		end.transform { it.failure }.isNull()
	}

	@Test
	fun `a process failure is the first writer and is the failure run throws`() {
		val context = contextWith(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "injected-fault"))

		val thrown = runCatching { context.run() }.exceptionOrNull()

		assertThat(thrown).isNotNull().isInstanceOf(ProcessFailedException::class)
		assertThat(context.runEnd.value?.failure).isSameInstanceAs(thrown)
		assertThat(context.runEnd.value?.stoppedByUser).isEqualTo(false)
	}

	@Test
	fun `a failure after the user stop was written is not recorded - the run is a user stop`() {
		val context = contextWith(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "after-the-stop"))
		// The user stop writes the end cause before the stop interrupts the run.
		context.runEnd.record(HostRunEnd.USER_STOP)

		// The failure is only logged: it did not stop the kernel, the run goes on to the main process's own stop.
		context.run()

		assertThat(context.runEnd.value).isSameInstanceAs(HostRunEnd.USER_STOP)
		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(END_TIME)
	}

	@Test
	fun `a user stop after a recorded process failure keeps the failure - the mirror case`() {
		val context = contextWith(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "before-the-stop"))
		assertFailure { context.run() }.isInstanceOf(ProcessFailedException::class)

		context.runEnd.record(HostRunEnd.USER_STOP)

		assertThat(context.runEnd.value?.failure).isNotNull().isInstanceOf(ProcessFailedException::class)
	}

	@Test
	fun `a watchdog stop written first wins over a failure its stop surfaces`() {
		val context = buildMinimalSimulation().tracked()
		context.setMainProcess(Scenario(context, listOf(WatchdogThenFail(context, FAIL_AT))))

		assertFailure { context.run() }.isInstanceOf(WatchdogStopException::class)

		assertThat(context.runEnd.value?.failure).isNotNull().isInstanceOf(WatchdogStopException::class)
	}

	@Test
	fun `a recorded process failure wins over a later watchdog cause of the same run - precedence pin`() {
		val context = contextWith(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "fails-first"))
		// The run end is delivered while the run is still current: a watchdog cause written there comes second.
		context.onRunEnded { context.endRunByWatchdog(WatchdogStopCause.DISPATCHER_IDLE) }

		assertFailure { context.run() }.isInstanceOf(ProcessFailedException::class)

		assertThat(context.runEnd.value?.failure).isNotNull().isInstanceOf(ProcessFailedException::class)
	}

	@Test
	fun `a run records into the end cause its owner prepared before it`() {
		val context = contextWith(FaultInjectionProcessFixture(failAt = FAIL_AT, name = "after-the-prepared-stop"))
		val prepared = context.prepareRunEnd()
		prepared.record(HostRunEnd.USER_STOP)

		context.run()

		assertThat(context.runEnd).isSameInstanceAs(prepared)
		assertThat(context.runEnd.value).isSameInstanceAs(HostRunEnd.USER_STOP)
	}

	@Test
	fun `an errorStop is the run end cause and not a graceful end`() {
		val context =
			buildMinimalSimulation().tracked().also {
				it.setMainProcess(Scenario(it, listOf(ErrorStopAt(it, ERROR_STOP_AT))))
			}

		context.run()

		val failure = context.runEnd.value?.failure
		assertThat(failure).isNotNull().isInstanceOf(SimulationException::class)
		assertThat(failure?.message).isEqualTo("error stop injected by the test")
		assertThat(failure?.cause).isNotNull().isInstanceOf(IllegalStateException::class)
		assertThat(context.runEnd.value?.stoppedByUser).isEqualTo(false)
	}

	@Test
	fun `an errorStop with a process failure records that failure itself`() {
		val failure = ProcessFailedException(IllegalStateException("fault"), "T1")

		assertThat(recordedFailureOfErrorStop(failure)).isSameInstanceAs(failure)
	}

	@Test
	fun `an errorStop with an engine retry bound records that failure itself`() {
		val failure = EngineRetryBoundException(IllegalStateException("retry bound"))

		assertThat(recordedFailureOfErrorStop(failure)).isSameInstanceAs(failure)
	}

	@Test
	fun `an errorStop with a watchdog stop records that failure itself`() {
		val failure = WatchdogStopException.of(WatchdogStopCause.DISPATCHER_IDLE, ERROR_STOP_AT)

		assertThat(recordedFailureOfErrorStop(failure)).isSameInstanceAs(failure)
	}

	@Test
	fun `an errorStop with an error that only suppresses a run failure keeps the error`() {
		val error =
			IllegalStateException("own message").apply {
				addSuppressed(ProcessFailedException(IllegalStateException("fault"), "T1"))
			}

		val recorded = recordedFailureOfErrorStop(error)

		assertThat(recorded?.message).isEqualTo("own message")
		assertThat(recorded?.cause).isSameInstanceAs(error)
	}

	@Test
	fun `a graceful stop before a run writes nothing`() {
		val context = contextWith()

		val _ = runCatching { context.stop() }

		assertThat(context.runEnd.value).isNull()
	}

	@Test
	fun `an errorStop before a run writes nothing`() {
		val context = contextWith()

		val _ = runCatching { context.errorStop(IllegalStateException("error stop injected by the test")) }

		assertThat(context.runEnd.value).isNull()
	}

	@Test
	fun `an errorStop after the user stop was written is not recorded - the run is a user stop`() {
		val context =
			buildMinimalSimulation().tracked().also {
				it.setMainProcess(Scenario(it, listOf(ErrorStopAt(it, ERROR_STOP_AT))))
			}
		// The user stop writes the end cause before the stop interrupts the run.
		context.runEnd.record(HostRunEnd.USER_STOP)

		context.run()

		assertThat(context.runEnd.value).isSameInstanceAs(HostRunEnd.USER_STOP)
	}

	private companion object {
		const val FAIL_AT = 4.0
		const val ERROR_STOP_AT = 3.0
		const val END_TIME = 10.0
	}
}
