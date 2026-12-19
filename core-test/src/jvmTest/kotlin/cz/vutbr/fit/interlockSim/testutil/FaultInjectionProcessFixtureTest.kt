/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.Severity
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import kotlin.test.Test

/**
 * Pins the fault-injection fixture (Issue #1451): it throws at the configured simulated time, and the
 * fault is the one the run reports. Pinning an activation after the target time (rejected with an
 * explanatory error) and the uncached pre-throw preview of the default fault belong here too.
 *
 * Until Issue #1112 the fault escaped to the thread's uncaught-exception handler (recorded here through
 * [UncaughtSimulationExceptions]) and the other processes kept running. Since #1112 the context ends the
 * run in the failing process's turn and `run()` throws a [ProcessFailedException] around the fault; these
 * tests pin that nothing escapes any more and that the run stopped at the fault. The run outcome itself is
 * pinned in `:core` (`ProcessFailureRunEndTest`, `ProcessFailureLoopRunEndTest`).
 */
class FaultInjectionProcessFixtureTest : CommonKoinTestBase() {
	/** Another process: counts one tick per simulated time unit, so it shows that the run goes on. */
	private class Witness : Process() {
		val tickTimes = mutableListOf<Double>()

		override suspend fun actions() {
			while (true) {
				hold(1.0)
				tickTimes += time()
			}
		}
	}

	/** Main process: starts [fixture] with a delay of [activationDelay], stops the run at [END_TIME]. */
	private class Scenario(
		private val context: DefaultSimulationContext,
		private val fixture: FaultInjectionProcessFixture,
		val witness: Witness,
		private val activationDelay: Double = 0.0
	) : LoopProcess() {
		override suspend fun startAction() {
			activate(fixture, delay = activationDelay)
			activate(witness)
		}

		override suspend fun iteration() {
			// Nothing to do: the work is in the two processes.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
			if (time() >= END_TIME) context.stop()
		}
	}

	/** What one run showed: the witness, the fault `run()` reported (its cause) and what escaped uncaught. */
	private class Outcome(
		val witness: Witness,
		val fault: Throwable?,
		val uncaught: List<Throwable>
	)

	private fun run(
		fixture: FaultInjectionProcessFixture,
		activationDelay: Double = 0.0
	): Outcome {
		val context = buildMinimalSimulation().tracked()
		val witness = Witness()
		context.setMainProcess(Scenario(context, fixture, witness, activationDelay))
		val recorded = UncaughtSimulationExceptions.record { runCatching { context.run() }.exceptionOrNull() }
		val failure = recorded.value
		assertThat(failure, name = "run() failure").isNotNull().isInstanceOf<ProcessFailedException>()
		return Outcome(witness, failure?.cause, recorded.uncaught)
	}

	@Test
	fun `the fixture throws at the configured time and the run ends there`() {
		val fixture = FaultInjectionProcessFixture(failAt = FAIL_AT)

		val outcome = run(fixture)

		assertThat(fixture.thrownAtTime).isEqualTo(FAIL_AT)
		assertThat(outcome.fault).isSameInstanceAs(fixture.throwable)
		assertThat(outcome.uncaught, name = "escaped uncaught").isEmpty()
		// Issue #1112: the witness ticked up to the fault and not after it.
		assertThat(outcome.witness.tickTimes.last()).isLessThanOrEqualTo(FAIL_AT)
	}

	@Test
	fun `the default throwable is a FATAL SimulationException that names the process`() {
		val fixture = FaultInjectionProcessFixture(failAt = FAIL_AT, name = "injected-fault")

		val fault = run(fixture).fault

		assertThat(fault).isNotNull().isInstanceOf<SimulationException>()
		val exception = fault as SimulationException
		assertThat(exception.severity).isEqualTo(Severity.FATAL)
		assertThat(exception.message.orEmpty()).contains("injected-fault")
		assertThat(exception.time).isEqualTo(FAIL_AT)
	}

	@Test
	fun `a configured throwable escapes as given`() {
		val custom = IllegalStateException("custom fault")
		val fixture = FaultInjectionProcessFixture(failAt = 2.5, throwable = custom)

		val fault = run(fixture).fault

		assertThat(fixture.thrownAtTime).isEqualTo(2.5)
		assertThat(fault).isSameInstanceAs(custom)
	}

	@Test
	fun `an activation after the target time is rejected with an IllegalStateException`() {
		val fixture = FaultInjectionProcessFixture(failAt = 4.0, name = "late-fault")

		// Activation at simulated time 5.0, past the failAt of 4.0: no fault, just the rejection.
		val fault = run(fixture, activationDelay = 5.0).fault

		assertThat(fault).isNotNull().isInstanceOf<IllegalStateException>()
		val rejection = fault as IllegalStateException
		assertThat(rejection.message.orEmpty()).contains("late-fault")
		assertThat(rejection.message.orEmpty()).contains("5.0")
		assertThat(rejection.message.orEmpty()).contains("4.0")
		assertThat(fixture.thrownAtTime).isNull()
	}

	@Test
	fun `a pre-run read of the throwable does not poison the default fault's model time`() {
		val fixture = FaultInjectionProcessFixture(failAt = FAIL_AT)

		// The read happens outside the run; a cached instance would carry that wrong model time.
		val preview = fixture.throwable

		val fault = run(fixture).fault

		assertThat(fixture.thrownAtTime).isEqualTo(FAIL_AT)
		val exception = fault as SimulationException
		assertThat(exception.time).isEqualTo(FAIL_AT)
		// The preview is a throwaway: the escaped fault is the instance built at the throw.
		assertThat(exception).isNotSameInstanceAs(preview)
	}

	private companion object {
		const val FAIL_AT = 4.0
		const val END_TIME = 10.0
	}
}
