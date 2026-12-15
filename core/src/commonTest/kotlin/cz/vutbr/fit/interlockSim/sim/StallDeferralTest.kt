/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.11 (Issue #1675): the decision at the 180 s stall horizon.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThan
import cz.vutbr.fit.interlockSim.sim.Train.Companion.OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS
import cz.vutbr.fit.interlockSim.sim.Train.Companion.OWNERSHIP_CONFLICT_WARN_HORIZON_SECONDS
import kotlin.test.Test

/**
 * Pins [StallDeferral.decideAtHorizon] and [StallDeferral.hardBoundFor] (Issue #1675): at the 180 s horizon and at
 * each 60 s re-check, an unbacked wait stops at once (with a wait-for cycle in the message when one is known), a backed
 * wait shorter than the hard bound is deferred to the next re-check, never past the bound, and a backed wait that
 * reaches the bound stops with the bound in the message.
 */
class StallDeferralTest {
	private val bound = StallDeferral.hardBoundFor(longestPlannedDwellSeconds = 1500.0)

	@Test
	fun hardBoundIsTheErrorHorizonPlusTheLongestPlannedDwell() {
		assertThat(bound, name = "Praha bound").isEqualTo(1680.0)
		assertThat(StallDeferral.hardBoundFor(0.0), name = "no timetable")
			.isEqualTo(OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS)
	}

	@Test
	fun hardBoundStaysBelowTheIdleBoundWheneverTheDwellTermIsPositive() {
		for (dwell in listOf(1.0, 600.0, 1500.0, 7200.0)) {
			for (configured in listOf(0.0, 20.0, 300.0)) {
				assertThat(StallDeferral.hardBoundFor(dwell), name = "bound for dwell $dwell, configured $configured")
					.isLessThan(IdleWorkWatchdog.boundFor(configured, dwell))
			}
		}
	}

	@Test
	fun unbackedWaitWithoutAKnownCycleStopsWithTodaysMessage() {
		val decision = StallVerdict(backedBy = null, cycle = null).decideAtHorizon(WAIT_START, AT_HORIZON, bound)

		assertThat(decision, name = "decision").isEqualTo(StallDecision.Stop(reason = null))
	}

	@Test
	fun unbackedWaitStopsAndNamesTheWaitForCycle() {
		val decision =
			StallVerdict(backedBy = null, cycle = listOf("Train #6", "Train #11"))
				.decideAtHorizon(WAIT_START, AT_HORIZON, bound)

		assertThat(decision, name = "decision")
			.isEqualTo(StallDecision.Stop("No train ahead can progress: wait-for cycle Train #6 -> Train #11 -> Train #6."))
	}

	@Test
	fun backedWaitIsDeferredToTheNextRecheck() {
		val decision = StallVerdict(backedBy = "Train #16", cycle = null).decideAtHorizon(WAIT_START, AT_HORIZON, bound)

		assertThat(decision, name = "decision")
			.isEqualTo(StallDecision.Defer("Train #16", AT_HORIZON + OWNERSHIP_CONFLICT_WARN_HORIZON_SECONDS))
	}

	@Test
	fun recheckNeverLiesPastTheBound() {
		val now = WAIT_START + bound - 10.0
		val decision = StallVerdict(backedBy = "Train #16", cycle = null).decideAtHorizon(WAIT_START, now, bound)

		assertThat(decision, name = "decision").isEqualTo(StallDecision.Defer("Train #16", WAIT_START + bound))
	}

	@Test
	fun backedWaitThatReachesTheBoundStopsAndNamesIt() {
		val decision =
			StallVerdict(backedBy = "Train #16", cycle = null).decideAtHorizon(WAIT_START, WAIT_START + bound, bound)

		assertThat(decision, name = "decision")
			.isEqualTo(StallDecision.Stop("The trains ahead still progressed, but the wait passed the bound of 1680 s."))
	}

	@Test
	fun withNoDwellTermABackedWaitStillStopsAtTheErrorHorizon() {
		val noDwell = StallDeferral.hardBoundFor(0.0)
		val decision = StallVerdict(backedBy = "Train #16", cycle = null).decideAtHorizon(WAIT_START, AT_HORIZON, noDwell)

		assertThat(decision, name = "decision")
			.isEqualTo(StallDecision.Stop("The trains ahead still progressed, but the wait passed the bound of 180 s."))
	}

	@Test
	fun runningOrDwellingTrainProgressesOnItsOwn() {
		assertThat(
			StallDeferral.progresses(stand = null, moving = true, dwelling = false, held = false, terminated = false),
			name = "running"
		).isEqualTo(true)
		assertThat(
			StallDeferral.progresses(FrontStand.PATH_WAIT, moving = false, dwelling = true, held = false, terminated = false),
			name = "dwelling (a dwell outranks a stand flag)"
		).isEqualTo(true)
	}

	@Test
	fun standingHeldOrTerminatedTrainDoesNotProgress() {
		for (stand in FrontStand.entries) {
			val progresses = StallDeferral.progresses(stand, moving = true, dwelling = false, held = false, terminated = false)
			assertThat(progresses, name = "$stand").isEqualTo(false)
		}
		assertThat(StallDeferral.progresses(null, moving = true, dwelling = true, held = true, terminated = false), "held")
			.isEqualTo(false)
		assertThat(StallDeferral.progresses(null, moving = true, dwelling = false, held = false, terminated = true), "gone")
			.isEqualTo(false)
	}

	@Test
	fun standingTrainWithoutAStandMarkDoesNotProgress() {
		assertThat(
			StallDeferral.progresses(stand = null, moving = false, dwelling = false, held = false, terminated = false),
			name = "stands with no mark (an unmarked stop, e.g. a mid-block standstill)"
		).isEqualTo(false)
	}

	private companion object {
		const val WAIT_START = 1144.25
		const val AT_HORIZON = WAIT_START + OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS
	}
}
