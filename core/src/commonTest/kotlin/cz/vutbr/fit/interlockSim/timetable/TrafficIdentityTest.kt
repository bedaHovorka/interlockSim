/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.9 (Issue #1641): the per-run identity of the traffic a run ran.
 */
package cz.vutbr.fit.interlockSim.timetable

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlin.test.Test

/**
 * [TrafficIdentity] (Issue #1641): the four run-JSON keys a run of a #1489 example needs for Goal 9C. The traffic seed
 * is the seed the traffic was built from; a timetable run adds the timetable revision, its level and the disturbance
 * range. Generator traffic has no timetable: its three timetable values are `null`, and `NONE` is kept for the
 * timetable setting without a disturbance.
 */
class TrafficIdentityTest {
	@Test
	fun generatorTrafficHasOnlyItsSeed() {
		assertThat(TrafficIdentity.generator(3L)).isEqualTo(
			TrafficIdentity(trafficSeed = 3L, timetableRevision = null, timetableLevel = null, disturbanceRange = null)
		)
	}

	@Test
	fun theNormalRangeOfThePeakNamesTheRevisionTheLevelAndTheRange() {
		val identity = TrafficIdentity.timetable(1L, PrahaPeakTimetable.Level.PEAK, ArrivalDisturbance.Normal(1L))

		assertThat(identity).isEqualTo(
			TrafficIdentity(1L, PrahaPeakTimetable.REVISION, PrahaPeakTimetable.Level.PEAK, DisturbanceRange.NORMAL)
		)
	}

	@Test
	fun thePeakWithoutDisturbanceIsTheNoneRange() {
		val identity = TrafficIdentity.timetable(0L, PrahaPeakTimetable.Level.PEAK, ArrivalDisturbance.None)

		assertThat(identity.disturbanceRange).isEqualTo(DisturbanceRange.NONE)
	}

	@Test
	fun theLevel16IsNamedByItsLevel() {
		val identity = TrafficIdentity.timetable(5L, PrahaPeakTimetable.Level.LEVEL_16, ArrivalDisturbance.Normal(5L))

		assertThat(identity.timetableLevel).isEqualTo(PrahaPeakTimetable.Level.LEVEL_16)
	}

	@Test
	fun theLateAndBunchedRangeRunsOnItsOwnLevelWithItsOwnSeed() {
		assertThat(TrafficIdentity.lateAndBunched(LateAndBunched(7L))).isEqualTo(
			TrafficIdentity(
				7L,
				PrahaPeakTimetable.REVISION,
				LateAndBunched.LEVEL,
				DisturbanceRange.LATE_AND_BUNCHED
			)
		)
	}
}
