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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * A normal rule-based `shuntingLoop` run is not stopped by the engine-liveness trigger of the run watchdog
 * (Issue #1485, trigger 1): with the default run harness the guard is armed on the real clock, the run reaches its
 * end time and its outcome equals that of the same run with the trigger switched off.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NormalShuntingLoopNotStoppedByEngineWatchdogTest : KoinTestBase() {
	/** The railway outcome of a run, without its wall-clock figures. */
	private data class Outcome(
		val endTime: Double?,
		val classification: RunEndClassification?,
		val trainsEntered: Int,
		val trainsExited: Int,
		val blockTransitions: Int,
		val failedReservations: Int
	)

	private fun runShuntingLoop(harness: RunHarnessSettings): Outcome {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = ShuntingLoop(context, endTime = END_TIME)
		wireSynchronousDispatcher(context, loop)
		context.setMainProcess(loop)
		context.runHarnessSettings = harness

		context.run()

		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		return Outcome(
			context.lastRunEndTime,
			summary.classification,
			summary.trainsEntered,
			summary.trainsExited,
			summary.blockTransitions,
			summary.failedReservations
		)
	}

	@Test
	fun `a normal shuntingLoop run with the watchdog armed reaches its end time with an unchanged outcome`() {
		assertThat(RunHarnessSettings.DEFAULT.watchdog.engineLiveness, name = "armed by default").isTrue()

		val armed = runShuntingLoop(RunHarnessSettings.DEFAULT)
		val unarmed =
			runShuntingLoop(RunHarnessSettings(watchdog = WatchdogSettings.DEFAULT.copy(engineLiveness = false)))

		assertThat(requireNotNull(armed.endTime), name = "run end time").isGreaterThan(END_TIME.toDouble())
		assertThat(armed.trainsExited, name = "trains exited").isGreaterThan(0)
		assertThat(armed, name = "outcome with the trigger armed").isEqualTo(unarmed)
	}

	private companion object {
		const val END_TIME = 600L
	}
}
