/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import kotlin.test.Test

/**
 * The pure clock of the watchdog's idle-work trigger (Issue #1485, trigger 2; ruling R2 and R3): it fires at
 * the first control step at which actionable work is pending and no command was carried out for longer than
 * the bound, counted in simulated seconds from the later of the last command and the step at which the work
 * began.
 */
class IdleWorkWatchdogTest {
	@Test
	fun `fires only once the bound has passed with work pending`() {
		val watchdog = IdleWorkWatchdog(BOUND)

		assertThat(watchdog.atControlStep(0.0, actionable = true, manualMode = false), "work begins").isFalse()
		assertThat(watchdog.atControlStep(BOUND, actionable = true, manualMode = false), "at the bound").isFalse()
		assertThat(watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = false), "past the bound")
			.isTrue()
	}

	@Test
	fun `never fires while no work is pending`() {
		val watchdog = IdleWorkWatchdog(BOUND)

		val fired = (0..TEN_BOUNDS).map { watchdog.atControlStep(it * STEP, actionable = false, manualMode = false) }

		assertThat(fired.any { it }).isFalse()
	}

	@Test
	fun `a command carried out restarts the idle time`() {
		val watchdog = IdleWorkWatchdog(BOUND)
		watchdog.atControlStep(0.0, actionable = true, manualMode = false)

		watchdog.noteCommandCarriedOut(BOUND)

		assertThat(watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = false)).isFalse()
		assertThat(watchdog.atControlStep(2 * BOUND, actionable = true, manualMode = false)).isFalse()
		assertThat(watchdog.atControlStep(2 * BOUND + STEP, actionable = true, manualMode = false)).isTrue()
	}

	@Test
	fun `work that disappears restarts the idle time when it comes back`() {
		val watchdog = IdleWorkWatchdog(BOUND)
		watchdog.atControlStep(0.0, actionable = true, manualMode = false)
		watchdog.atControlStep(BOUND - STEP, actionable = false, manualMode = false)

		assertThat(watchdog.atControlStep(BOUND, actionable = true, manualMode = false), "work begins again")
			.isFalse()
		assertThat(watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = false)).isFalse()
		assertThat(watchdog.atControlStep(2 * BOUND + STEP, actionable = true, manualMode = false)).isTrue()
	}

	@Test
	fun `a step in MANUAL mode restarts the idle time`() {
		val watchdog = IdleWorkWatchdog(BOUND)
		watchdog.atControlStep(0.0, actionable = true, manualMode = false)

		assertThat(watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = true), "MANUAL never fires")
			.isFalse()
		assertThat(watchdog.atControlStep(BOUND + 2 * STEP, actionable = true, manualMode = false)).isFalse()
		assertThat(watchdog.atControlStep(2 * BOUND + 2 * STEP, actionable = true, manualMode = false)).isTrue()
	}

	@Test
	fun `a refused command is not noted so it does not restart the idle time`() {
		// A refusal never reaches noteCommandCarriedOut (ruling R3): the step only notes APPLIED outcomes.
		val watchdog = IdleWorkWatchdog(BOUND)
		watchdog.atControlStep(0.0, actionable = true, manualMode = false)

		assertThat(watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = false)).isTrue()
	}

	@Test
	fun `a second run on the same clock fires at the same step as the first`() {
		val watchdog = IdleWorkWatchdog(BOUND)
		val steps = (0..TEN_BOUNDS).map { it * STEP }

		fun firstFire() = steps.firstOrNull { watchdog.atControlStep(it, actionable = true, manualMode = false) }

		val firstRun = firstFire()
		val secondRun = firstFire()

		assertThat(firstRun, name = "first run fire").isEqualTo(BOUND + STEP)
		assertThat(secondRun, name = "second run fire").isEqualTo(firstRun)
	}

	@Test
	fun `a command late in the previous run does not delay the next run`() {
		val watchdog = IdleWorkWatchdog(BOUND)
		watchdog.atControlStep(0.0, actionable = true, manualMode = false)
		watchdog.noteCommandCarriedOut(LATE_COMMAND)
		watchdog.atControlStep(LATE_COMMAND + STEP, actionable = true, manualMode = false)

		val fires =
			(0..TEN_BOUNDS).map { it * STEP }.filter { watchdog.atControlStep(it, actionable = true, manualMode = false) }

		assertThat(fires).isEqualTo(listOf(BOUND + STEP))
	}

	@Test
	fun `reset clears a fire`() {
		val watchdog = IdleWorkWatchdog(BOUND)
		watchdog.atControlStep(0.0, actionable = true, manualMode = false)
		watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = false)

		watchdog.reset()

		assertThat(watchdog.atControlStep(0.0, actionable = true, manualMode = false)).isFalse()
		assertThat(watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = false)).isTrue()
	}

	@Test
	fun `fires once`() {
		val watchdog = IdleWorkWatchdog(BOUND)
		watchdog.atControlStep(0.0, actionable = true, manualMode = false)
		watchdog.atControlStep(BOUND + STEP, actionable = true, manualMode = false)

		assertThat(watchdog.atControlStep(BOUND + 2 * STEP, actionable = true, manualMode = false)).isFalse()
	}

	@Test
	fun `the bound covers the longest planned dwell plus the running-time allowance`() {
		assertThat(IdleWorkWatchdog.boundFor(configured = 300.0, longestPlannedDwellSeconds = 1500.0)).isEqualTo(1800.0)
		assertThat(IdleWorkWatchdog.boundFor(configured = 2000.0, longestPlannedDwellSeconds = 1500.0)).isEqualTo(2000.0)
	}

	@Test
	fun `with no planned dwell the dwell term is zero and the configured bound is used`() {
		// Ruling R2: "the dwell term is 0 until a timetable is wired", so a scenario with no timetable keeps
		// its configured bound, a short test bound included.
		assertThat(IdleWorkWatchdog.boundFor(configured = 300.0, longestPlannedDwellSeconds = 0.0)).isEqualTo(300.0)
		assertThat(IdleWorkWatchdog.boundFor(configured = 20.0, longestPlannedDwellSeconds = 0.0)).isEqualTo(20.0)
	}

	private companion object {
		const val BOUND = 20.0
		const val STEP = 2.0
		const val TEN_BOUNDS = 100
		const val LATE_COMMAND = 500.0
	}
}
