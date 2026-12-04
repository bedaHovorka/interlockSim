/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.watchdog

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import kotlin.test.Test

/**
 * The budget of the watchdog's engine-liveness trigger (Issue #1485, trigger 1; ruling R1), driven by fake time:
 * the guard reads the wall clock only through its injected clock and is ticked by hand, so no test sleeps.
 *
 * Trigger 1 fires at a check when the run's wall time W (exempt time not counted) is past
 * `floor + Σ (floorPerSimSecond + margin × pace) × Δsim` and simulated time did not advance since the previous
 * check. A fire cancels the run; if the run has not returned a grace period later, the guard writes the minimal
 * run JSON (`engineStallSink`) and then calls the exit action with code 3.
 */
class WatchdogBudgetFakeTimeTest {
	/** A guard on a fake clock, with every effect it may cause recorded in order (ruling R7 (c)). */
	private class Harness(
		settings: WatchdogSettings = WatchdogSettings.DEFAULT,
		var pace: Double = 0.0,
		var exempt: Boolean = false
	) {
		var nowNanos: Long = START_NANOS
		val heartbeat = RunHeartbeat()
		val effects = mutableListOf<String>()
		val guard =
			EngineLivenessGuard.create(
				harness =
					RunHarnessSettings(
						watchdog = settings,
						clock = { nowNanos },
						engineStallSink = { report -> effects += "sink@${report.simTime}" },
						exitAction = { code -> effects += "exit($code)" }
					),
				heartbeat = heartbeat,
				pace = { pace },
				exempt = { exempt },
				cancelRun = { effects += "cancel" }
			)

		/** Advance the fake clock by [seconds] in one-second checks; the verdicts other than RUNNING. */
		fun runFor(seconds: Int): List<EngineLivenessWatchdog.Verdict> =
			(1..seconds)
				.map {
					nowNanos += NANOS_PER_SECOND
					guard.tick()
				}.filter { it != EngineLivenessWatchdog.Verdict.RUNNING }
	}

	@Test
	fun `a legal run at the slowest pace does not fire`() {
		val harness = Harness(pace = SLOWEST_PACE)

		// A run paced at 10 wall s per simulated second: each 2 s control step is published, then slept for 20 s.
		var simTime = 0.0
		repeat(LONG_RUN_STEPS) {
			simTime += STEP
			harness.heartbeat.publish(simTime)
			assertThat(harness.runFor((STEP * SLOWEST_PACE).toInt()), "verdicts at t=$simTime").isEmpty()
		}

		assertThat(harness.effects).isEmpty()
		assertThat(harness.guard.fired).isFalse()
	}

	@Test
	fun `frozen simulated time fires once the 120 s floor has passed`() {
		val harness = Harness()

		assertThat(harness.runFor(FLOOR_SECONDS), "up to the floor").isEmpty()
		assertThat(harness.runFor(1), "one check past the floor").containsExactly(EngineLivenessWatchdog.Verdict.FIRED)

		assertThat(harness.effects).containsExactly("cancel")
		assertThat(harness.guard.fired).isTrue()
	}

	@Test
	fun `a stall after progress is judged against the budget of the simulated time reached`() {
		val harness = Harness()
		harness.heartbeat.publish(REACHED)
		assertThat(harness.runFor(1)).isEmpty()

		// Budget: 120 + 0.05 × 1000 = 170 s of wall time; one second has passed already.
		assertThat(harness.runFor(BUDGET_AT_REACHED - 1), "within the budget").isEmpty()
		assertThat(harness.runFor(1)).containsExactly(EngineLivenessWatchdog.Verdict.FIRED)
	}

	@Test
	fun `a run over its budget that still advances does not fire`() {
		val harness = Harness()

		var simTime = 0.0
		repeat(SLOW_CHECKS) {
			simTime += TINY_STEP
			harness.heartbeat.publish(simTime)
			assertThat(harness.runFor(1), "verdicts at t=$simTime").isEmpty()
		}

		// Far past the floor by now: the first check at which simulated time stands still fires.
		assertThat(harness.runFor(1)).containsExactly(EngineLivenessWatchdog.Verdict.FIRED)
	}

	@Test
	fun `exempt wall time is not counted`() {
		val harness = Harness(exempt = true)

		assertThat(harness.runFor(LONG_PAUSE_SECONDS), "while paused").isEmpty()
		harness.exempt = false
		assertThat(harness.runFor(FLOOR_SECONDS), "up to the floor after the pause").isEmpty()
		assertThat(harness.runFor(1)).containsExactly(EngineLivenessWatchdog.Verdict.FIRED)
	}

	@Test
	fun `grace expiry writes the run JSON first and then calls the exit action with code 3`() {
		val harness = Harness()
		harness.heartbeat.publish(STALLED_AT)

		harness.runFor(STALL_TO_FIRE)
		assertThat(harness.effects, "at the fire").containsExactly("cancel")
		assertThat(harness.runFor(GRACE_SECONDS - 1), "within the grace period").isEmpty()
		assertThat(harness.runFor(1)).containsExactly(EngineLivenessWatchdog.Verdict.GRACE_EXPIRED)

		assertThat(harness.effects).containsExactly("cancel", "sink@$STALLED_AT", "exit(${ENGINE_STALLED_EXIT_CODE})")
		assertThat(harness.runFor(FLOOR_SECONDS), "nothing after the grace expiry").isEmpty()
		assertThat(harness.effects.size).isEqualTo(3)
	}

	@Test
	fun `a run that returns within the grace period calls neither the sink nor the exit action`() {
		val harness = Harness()
		harness.heartbeat.publish(STALLED_AT)
		harness.runFor(STALL_TO_FIRE)

		harness.runFor(GRACE_SECONDS / 2)
		harness.guard.close()

		assertThat(harness.runFor(FLOOR_SECONDS)).isEmpty()
		assertThat(harness.effects).containsExactly("cancel")
		assertThat(harness.guard.fired, "the run still ended as stalled").isTrue()
	}

	@Test
	fun `a run that returns before a fire is never stopped`() {
		val harness = Harness()
		harness.runFor(FLOOR_SECONDS / 2)

		harness.guard.close()

		assertThat(harness.runFor(FLOOR_SECONDS * 2)).isEmpty()
		assertThat(harness.effects).isEmpty()
		assertThat(harness.guard.fired).isFalse()
	}

	@Test
	fun `with the trigger switched off a frozen run never fires`() {
		val harness = Harness(settings = WatchdogSettings.DEFAULT.copy(engineLiveness = false))

		assertThat(harness.runFor(FLOOR_SECONDS * 10)).isEmpty()
		assertThat(harness.effects).isEmpty()
	}

	@Test
	fun `the committed defaults are the ruling's values`() {
		val defaults = WatchdogSettings.DEFAULT

		assertThat(defaults.engineLiveness).isTrue()
		assertThat(defaults.margin).isEqualTo(1.5)
		assertThat(defaults.floorSeconds).isEqualTo(120.0)
		assertThat(defaults.floorSecondsPerSimSecond).isEqualTo(0.05)
		assertThat(defaults.graceSeconds).isEqualTo(10.0)
		assertThat(defaults.checkIntervalSeconds).isEqualTo(1.0)
		assertThat(ENGINE_STALLED_EXIT_CODE).isEqualTo(3)
	}

	private companion object {
		const val START_NANOS = 1_000_000_000L
		const val NANOS_PER_SECOND = 1_000_000_000L
		const val FLOOR_SECONDS = 120
		const val GRACE_SECONDS = 10
		const val SLOWEST_PACE = 10.0
		const val STEP = 2.0
		const val LONG_RUN_STEPS = 300
		const val REACHED = 1000.0
		const val BUDGET_AT_REACHED = 170
		const val TINY_STEP = 0.001
		const val SLOW_CHECKS = 1000
		const val LONG_PAUSE_SECONDS = 1000
		const val STALLED_AT = 42.0

		/** From the stall at [STALLED_AT] to the fire: 120 + 0.05 × 42 = 122.1 s, so the 123rd check fires. */
		const val STALL_TO_FIRE = 123
	}
}
