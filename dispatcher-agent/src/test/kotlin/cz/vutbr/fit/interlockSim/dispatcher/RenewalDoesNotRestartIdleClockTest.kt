/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionSubject
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import org.junit.jupiter.api.Test

/**
 * The idle-clock filter of Issue #1589 (traffic-simulation-expert ruling 2026-12-08, amending ruling R3 of #1485):
 * a carried-out renewal is a drained command of its author, but it lets no train move, so
 * [IdleWorkWatchdogStep.commandSink] does not note it into the idle clock. Every outcome still reaches the next sink.
 * Outside a simulation the sink notes at simulated time 0, so the clock is armed before it, at [ARMED_AT]: a note at 0
 * moves the idle start forward by 50 seconds, and the check at [CHECK_AT] tells the two apart.
 */
class RenewalDoesNotRestartIdleClockTest {
	private val watchdog = IdleWorkWatchdog(BOUND)
	private val passed = mutableListOf<ActionOutcome>()
	private val sink = IdleWorkWatchdogStep.commandSink(watchdog) { passed += it }

	private fun applied(
		decisionKind: String,
		subject: ActionSubject
	) = ActionOutcome(ActionPhase.APPLIED, null, AuthoredAction(ActionAuthor.LLM, "", decisionKind, 1L), subject)

	/** Work pending from [ARMED_AT]; [outcome] reaches the sink at 0; whether the bound is passed at [CHECK_AT]. */
	private fun firesAfter(outcome: ActionOutcome): Boolean {
		watchdog.atControlStep(ARMED_AT, actionable = true, manualMode = false)
		sink.onActionOutcome(outcome)
		return watchdog.atControlStep(CHECK_AT, actionable = true, manualMode = false)
	}

	@Test
	fun `an applied renewal is passed on and does not restart the idle clock`() {
		val renewal = applied("RenewRoute", ActionSubject(RENEW_ROUTE_COMMAND, ""))

		assertThat(firesAfter(renewal), name = "idle bound reached").isTrue()
		assertThat(passed, name = "outcomes passed on").containsExactly(renewal)
	}

	@Test
	fun `an applied route request still restarts the idle clock`() {
		val request = applied("RequestRoute", ActionSubject("request_route", "T1", "A", "B"))

		assertThat(firesAfter(request), name = "idle bound reached").isFalse()
		assertThat(passed, name = "outcomes passed on").containsExactly(request)
	}

	private companion object {
		const val BOUND = 100.0

		/** Work pending since 50 s before the note at 0. */
		const val ARMED_AT = -50.0

		/** 140 s after [ARMED_AT] (past the bound), 90 s after the note (inside it). */
		const val CHECK_AT = 90.0
	}
}
