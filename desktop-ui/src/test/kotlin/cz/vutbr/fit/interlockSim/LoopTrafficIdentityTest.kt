/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (Issue #1641): the traffic identity of a loop traffic follows its seed.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import org.junit.jupiter.api.Test

/**
 * Pins [ExampleRegistry.LoopTraffic.identity] (Issue #1641, kotlin-tech-lead review of #1687): generator traffic
 * records the seed it runs with, also when the traffic is a copy of [ExampleRegistry.LoopTraffic.DEFAULT] with
 * another seed (the replay targets of `shuntingLoopAI` and `cervenyUjezdAI`); a timetable identity given at
 * construction is kept.
 */
class LoopTrafficIdentityTest {
	@Test
	fun `a copy of the default traffic with another seed records that seed`() {
		val traffic = ExampleRegistry.LoopTraffic.DEFAULT.copy(seed = 7L)

		assertThat(traffic.identity, name = "identity").isEqualTo(TrafficIdentity.generator(7L))
	}

	@Test
	fun `a timetable identity given at construction is kept`() {
		val timetable = TrafficIdentity.timetable(5L, PrahaPeakTimetable.Level.PEAK, ArrivalDisturbance.Normal(5L))
		val traffic =
			ExampleRegistry.LoopTraffic(maxConcurrentTrains = null, seed = 5L, maxTrains = null, identityOverride = timetable)

		assertThat(traffic.identity, name = "identity").isEqualTo(timetable)
	}
}
