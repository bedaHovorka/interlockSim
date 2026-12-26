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
import assertk.assertions.prop
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.exceptions.DispatcherIdleException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.RunEnded
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The same-thread end of a run by the run watchdog (Issue #1485): `SimulationEnvironment.endRunByWatchdog`,
 * called on the simulation thread at a control step, stops the kernel there, the run end is delivered as an
 * early stop, and `run()` then throws the [WatchdogStopException] of its cause.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WatchdogStopRunEndTest : KoinTestBase() {
	private fun loopStoppedAt(
		context: DefaultSimulationContext,
		stopAt: Double,
		vararg causes: WatchdogStopCause
	): ShuntingLoop {
		val loop = ShuntingLoop(context, endTime = END_TIME)
		loop.controlStepListener =
			ControlStepListener {
				if (Process.time() >= stopAt) causes.forEach { context.endRunByWatchdog(it) }
			}
		context.setMainProcess(loop)
		return loop
	}

	@Test
	fun `a watchdog stop at a control step ends the run there and run() throws its exception after the run end`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = loopStoppedAt(context, STOP_AT, WatchdogStopCause.DISPATCHER_IDLE)
		val ended = mutableListOf<RunEnded>()
		context.onRunEnded { ended += it }

		assertFailure { context.run() }
			.isInstanceOf(DispatcherIdleException::class)
			.prop(WatchdogStopException::simTime)
			.isEqualTo(STOP_AT)

		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(STOP_AT)
		assertThat(ended.map { it.endTimeReached }, name = "run ends delivered").isEqualTo(listOf(false))
		assertThat(loop.isSimActive(), name = "sim-active flag the async driver polls").isFalse()
		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.classification).isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	@Test
	fun `the first watchdog cause of a run is the one recorded`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		loopStoppedAt(context, STOP_AT, WatchdogStopCause.DISPATCHER_IDLE, WatchdogStopCause.ENGINE_STALLED)

		assertFailure { context.run() }
			.isInstanceOf(WatchdogStopException::class)
			.prop(WatchdogStopException::stopCause)
			.isEqualTo(WatchdogStopCause.DISPATCHER_IDLE)
	}

	private companion object {
		const val END_TIME = 600L

		/** A control-step time: control steps fire every 2 simulated seconds from t = 0. */
		const val STOP_AT = 40.0
	}
}
