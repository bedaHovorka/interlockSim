/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issues #1675 and #1976: when a wait ends the run, and which train progresses on its own.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.sim.Train.Companion.OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS
import kotlin.test.Test

/**
 * Pins [StandstillClock] and [StallDeferral.progresses] (Issues #1675, #1976): a wait is a standstill when it was not
 * backed for 60 s without a break, and never before 180 s; a backed wait has no upper limit.
 */
class StallDeferralTest {
	private val clock = StandstillClock()

	/** Asks [clock] once a second, as the events of a run do; returns the wait length at the standstill. */
	private fun standstillAfter(
		until: Int = LONG_RUN,
		isBacked: (Int) -> Boolean
	): Int? =
		(0..until).firstOrNull { waited ->
			clock.isStandstill(WAIT_START, WAIT_START + waited) { isBacked(waited) }
		}

	@Test
	fun waitThatIsNeverBackedStopsAtTheOldHorizon() {
		assertThat(standstillAfter { false }, name = "stop").isEqualTo(OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS.toInt())
	}

	@Test
	fun backedWaitHasNoUpperLimit() {
		assertThat(standstillAfter { true }, name = "stop").isEqualTo(null)
	}

	@Test
	fun waitStopsSixtySecondsAfterItsLastSupport() {
		assertThat(standstillAfter { it <= 500 }, name = "stop").isEqualTo(560)
	}

	@Test
	fun shortSupportRestartsTheSixtySeconds() {
		assertThat(standstillAfter { it <= 500 || it in 553..555 }, name = "stop").isEqualTo(614)
	}

	@Test
	fun supportThatEndsEarlyDoesNotStopTheRunBeforeTheOldHorizon() {
		assertThat(standstillAfter { it <= 100 }, name = "ends before the observed part").isEqualTo(180)
		clock.reset()
		assertThat(standstillAfter { it <= 119 }, name = "ends just before the observed part").isEqualTo(180)
		clock.reset()
		assertThat(standstillAfter { it <= 130 }, name = "ends inside the observed part").isEqualTo(190)
	}

	@Test
	fun supportIsAlwaysAskedBeforeTheStop() {
		fun standstillAt(
			waited: Double,
			backed: Boolean
		) = clock.isStandstill(WAIT_START, WAIT_START + waited) { backed }

		assertThat(standstillAt(120.0, backed = true), name = "backed").isFalse()
		assertThat(standstillAt(179.5, backed = false), name = "before the horizon").isFalse()
		assertThat(standstillAt(180.0, backed = true), name = "due, asked again after 0.5 s and backed").isFalse()
		assertThat(standstillAt(239.5, backed = false), name = "59.5 s after the last support").isFalse()
		assertThat(standstillAt(240.0, backed = false), name = "60 s after the last support").isTrue()
	}

	@Test
	fun supportIsNotAskedWhileItCannotMatter() {
		val askedAt = mutableListOf<Int>()
		standstillAfter(until = 125) { askedAt.add(it) }

		assertThat(askedAt, name = "wait lengths at which support was asked").isEqualTo(listOf(120, 122, 124))
	}

	@Test
	fun resetForgetsTheSupportOfAnEarlierWait() {
		standstillAfter(until = 200) { true }
		clock.reset()

		assertThat(clock.isStandstill(WAIT_START, WAIT_START + 200.0) { false }, name = "a new wait, never backed").isTrue()
	}

	@Test
	fun runningOrDwellingTrainProgressesOnItsOwn() {
		assertThat(
			StallDeferral.progresses(stand = null, moving = true, dwelling = false, held = false, terminated = false),
			name = "running"
		).isTrue()
		assertThat(
			StallDeferral.progresses(FrontStand.PATH_WAIT, moving = false, dwelling = true, held = false, terminated = false),
			name = "dwelling (a dwell outranks a stand flag)"
		).isTrue()
	}

	@Test
	fun standingOrTerminatedTrainDoesNotProgress() {
		for (stand in FrontStand.entries) {
			val progresses = StallDeferral.progresses(stand, moving = true, dwelling = false, held = false, terminated = false)
			assertThat(progresses, name = "$stand").isFalse()
		}
		assertThat(StallDeferral.progresses(null, moving = true, dwelling = false, held = false, terminated = true), "gone")
			.isFalse()
	}

	@Test
	fun heldTrainProgressesOnlyWhileItMoves() {
		assertThat(StallDeferral.progresses(null, moving = true, dwelling = false, held = true, terminated = false), "moves")
			.isTrue()
		assertThat(StallDeferral.progresses(null, moving = false, dwelling = true, held = true, terminated = false), "dwells")
			.isFalse()
	}

	@Test
	fun standingTrainWithoutAStandMarkDoesNotProgress() {
		assertThat(
			StallDeferral.progresses(stand = null, moving = false, dwelling = false, held = false, terminated = false),
			name = "stands with no mark (an unmarked stop, e.g. a mid-block standstill)"
		).isFalse()
	}

	private companion object {
		/** Whole seconds, so that the sums in this test are exact. */
		const val WAIT_START = 1144.25
		const val LONG_RUN = 5000
	}
}
