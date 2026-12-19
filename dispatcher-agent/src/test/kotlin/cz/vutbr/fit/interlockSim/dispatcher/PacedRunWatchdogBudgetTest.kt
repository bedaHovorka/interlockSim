/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.context.watchdog.EngineLivenessGuard
import cz.vutbr.fit.interlockSim.context.watchdog.EngineLivenessWatchdog
import cz.vutbr.fit.interlockSim.context.watchdog.RunHeartbeat
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The watchdog budget of a paced run (Issue #1618, ADR part 1 §4, #1485): the pacing controller's `watchdogPace` is
 * the pace at its minimum speed, so a slow, legal run paced at the minimum does not fire trigger 1, while the user's
 * pace alone would. Fake time drives the real guard, as in `WatchdogBudgetFakeTimeTest`; no test sleeps.
 */
@DisplayName("A slow paced run keeps within the watchdog budget (Issue #1618)")
class PacedRunWatchdogBudgetTest {
	private companion object {
		const val NANOS_PER_SECOND = 1_000_000_000L
		const val STEP = 2.0
		const val MINIMUM = 0.1
		const val USER_SPEED = 2.0
		const val STEPS = 40
	}

	/** Runs [STEPS] control steps, each published and then slept at the minimum rate; the verdicts but RUNNING. */
	private fun slowPacedRun(controller: SimulationController): List<EngineLivenessWatchdog.Verdict> {
		var nowNanos = 0L
		val heartbeat = RunHeartbeat()
		val guard =
			EngineLivenessGuard.create(
				harness = RunHarnessSettings(watchdog = WatchdogSettings.DEFAULT, clock = { nowNanos }),
				heartbeat = heartbeat,
				pace = controller::watchdogPace,
				exempt = controller::isWallClockExempt,
				cancelRun = {}
			)
		val verdicts = mutableListOf<EngineLivenessWatchdog.Verdict>()
		var simTime = 0.0
		repeat(STEPS) {
			simTime += STEP
			heartbeat.publish(simTime)
			repeat((STEP / MINIMUM).toInt()) {
				nowNanos += NANOS_PER_SECOND
				verdicts += guard.tick()
			}
		}
		return verdicts.filter { it != EngineLivenessWatchdog.Verdict.RUNNING }
	}

	@Test
	fun `a run paced at the minimum does not fire trigger 1, though the user's pace alone would`() {
		val delegate = RecordingPacedDelegate(userSpeed = USER_SPEED)
		val paced = PacingSimulationController(delegate, delegate, DispatcherPacing({ 300.0 }, MINIMUM))

		assertThat(slowPacedRun(paced), name = "paced: budget at the minimum speed").isEmpty()
		assertThat(slowPacedRun(delegate), name = "the user's 2x pace alone").isNotEmpty()
	}

	@Test
	fun `the watchdog pace is never shorter than the delegate's own pace`() {
		val slowUser = RecordingPacedDelegate(userSpeed = SimulationPacing.MIN_SPEED / 2)
		val paced = PacingSimulationController(slowUser, slowUser, DispatcherPacing({ 300.0 }, MINIMUM))

		assertThat(paced.watchdogPace(), name = "watchdog pace").isEqualTo(slowUser.watchdogPace())
	}
}
