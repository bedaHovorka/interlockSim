/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.ksimulantenbande.kdisco.DiscoException
import cz.vutbr.fit.interlockSim.context.HostRunEnd
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.DispatcherIdleException
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.exceptions.MainProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * The end cause a headless or GUI run records when `run()` threw (Issue #1112): [RunFailureEnd.of] for
 * `Main.runAndReport` and [RunFailureEnd.guiRunEndCause] for the GUI's STOPPED transition.
 */
@DisplayName("A run that a failure ended records its own end cause (Issue #1112)")
class RunFailureEndTest {
	private val processFailure = ProcessFailedException(IllegalStateException("fault injected by the test"), "T1")
	private val retryBound = EngineRetryBoundException(DiscoException("retry bound injected by the test"))

	@Test
	fun `a process failure ends as PROCESS_FAILED with its record`() {
		val end = RunFailureEnd.of(processFailure)

		assertThat(end.cause).isEqualTo(RunEndCause.PROCESS_FAILED)
		assertThat(end.processFailure).isEqualTo(processFailure.processFailure)
	}

	@Test
	fun `a main-process failure ends as PROCESS_FAILED too`() {
		val main = MainProcessFailedException(IllegalStateException("main fault"), "Main")

		assertThat(RunFailureEnd.of(main).cause).isEqualTo(RunEndCause.PROCESS_FAILED)
	}

	@Test
	fun `the kernel retry bound ends as ENGINE_RETRY_BOUND without a process failure`() {
		val end = RunFailureEnd.of(retryBound)

		assertThat(end.cause).isEqualTo(RunEndCause.ENGINE_RETRY_BOUND)
		assertThat(end.processFailure).isNull()
	}

	@Test
	fun `a watchdog stop ends with the watchdog's own end cause - Issue 1485`() {
		assertThat(RunFailureEnd.of(DispatcherIdleException(IDLE_AT)).cause).isEqualTo(RunEndCause.DISPATCHER_IDLE)
		assertThat(RunFailureEnd.of(EngineStalledException(IDLE_AT)).cause).isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(RunFailureEnd.of(DispatcherIdleException(IDLE_AT)).processFailure).isNull()
	}

	@Test
	fun `a failure-bound stop ends as DISPATCHER_FAILURE_BOUND - Issue 1585`() {
		val failure = WatchdogStopException.of(WatchdogStopCause.DISPATCHER_FAILURE_BOUND, IDLE_AT)

		assertThat(failure.stopCause).isEqualTo(WatchdogStopCause.DISPATCHER_FAILURE_BOUND)
		assertThat(failure.simTime).isEqualTo(IDLE_AT)
		assertThat(RunFailureEnd.of(failure).cause).isEqualTo(RunEndCause.DISPATCHER_FAILURE_BOUND)
		assertThat(RunFailureEnd.of(failure).processFailure).isNull()
	}

	@Test
	fun `failureOf finds a watchdog stop itself or as a suppressed throwable - Issue 1485`() {
		val idle = DispatcherIdleException(IDLE_AT)
		val cancellation = CancellationException("run-end cancellation").apply { addSuppressed(idle) }

		assertThat(RunFailureEnd.failureOf(idle)).isSameInstanceAs(idle)
		assertThat(RunFailureEnd.failureOf(cancellation)).isSameInstanceAs(idle)
		assertThat(RunFailureEnd.guiRunEndCause(HostRunEnd.ended(idle)))
			.isEqualTo(RunEndCause.DISPATCHER_IDLE)
	}

	@Test
	fun `bare process control ends as TERMINATED_EARLY`() {
		val end = RunFailureEnd.of(null)

		assertThat(end.cause).isEqualTo(RunEndCause.TERMINATED_EARLY)
		assertThat(end.processFailure).isNull()
	}

	@Test
	fun `failureOf finds the run failure itself or as a suppressed throwable`() {
		val cancellation = CancellationException("run-end cancellation").apply { addSuppressed(processFailure) }

		assertThat(RunFailureEnd.failureOf(processFailure)).isSameInstanceAs(processFailure)
		assertThat(RunFailureEnd.failureOf(retryBound)).isSameInstanceAs(retryBound)
		assertThat(RunFailureEnd.failureOf(cancellation)).isSameInstanceAs(processFailure)
		assertThat(RunFailureEnd.failureOf(CancellationException("bare"))).isNull()
	}

	@Test
	fun `a GUI run that a process failure ended is PROCESS_FAILED, not a natural completion`() {
		assertThat(RunFailureEnd.guiRunEndCause(HostRunEnd.ended(processFailure)))
			.isEqualTo(RunEndCause.PROCESS_FAILED)
		assertThat(RunFailureEnd.guiRunEndCause(HostRunEnd.ended(retryBound)))
			.isEqualTo(RunEndCause.ENGINE_RETRY_BOUND)
	}

	@Test
	fun `a GUI run without a failure keeps the natural and the manual cause`() {
		assertThat(RunFailureEnd.guiRunEndCause(HostRunEnd.ended(null)))
			.isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(RunFailureEnd.guiRunEndCause(HostRunEnd.USER_STOP))
			.isEqualTo(RunEndCause.MANUAL_STOP)
	}

	@Test
	fun `a GUI run the engine-liveness watchdog abandoned is ENGINE_STALLED - Issue 1586`() {
		val stalled = EngineStalledException(IDLE_AT)

		assertThat(RunFailureEnd.guiRunEndCause(HostRunEnd.abandoned(stalled, IDLE_AT)))
			.isEqualTo(RunEndCause.ENGINE_STALLED)
	}

	@Test
	fun `a GUI run with no recorded end cause is a natural completion - Issue 1586`() {
		assertThat(RunFailureEnd.guiRunEndCause(null)).isEqualTo(RunEndCause.NATURAL_COMPLETION)
	}

	private companion object {
		const val IDLE_AT = 42.0
	}
}
