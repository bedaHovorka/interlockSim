/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.11 (Issue #1675): the backed-wait deferral of the 180 s stall stop on Praha timetable runs.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.endsWith
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.FirstTrainOwnershipConflict
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NavigationDecoratingContext
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.LateAndBunched
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.test.get

/**
 * The stall deferral of Issue #1675 on control runs of the Praha timetable with the synchronous rule-based
 * dispatcher: a wait backed by a train in its planned dwell is not stopped at 180 s but re-checked every 60 s, and the
 * first re-check that finds it unbacked ends the run naming a wait-for cycle ([LateAndBunched] seed 20 under this
 * dispatcher), a wait whose trains ahead stop progressing ends the run and names the cycle (seed 13), a loop without
 * the deferral keeps today's 180 s stop and message, and a never-extended train in a timetable run (the #943 case:
 * its route ahead is free, so nothing backs it) still stops at the same second as without the deferral.
 */
@Tag("integration-test")
class PrahaBackedWaitRunTest : KoinTestBase() {
	private class Run(
		val endTime: Double?,
		val errors: List<String>
	)

	private fun run(
		arrivals: PlannedArrivals,
		deferral: Boolean,
		endTime: Long = LATE_BUNCHED_HORIZON,
		stallFirstTrain: Boolean = false
	): Run {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts()
		val errors = mutableListOf<String>()
		val realNav = ctx.getRoutingServices().getTrainNavigationService()
		val nav = if (stallFirstTrain) FirstTrainOwnershipConflict(realNav).navigation else realNav
		val env = NavigationDecoratingContext(ctx, nav) { errors += it.message.orEmpty() }
		val loop = ShuntingLoop(env, endTime, plannedArrivals = arrivals)
		if (deferral) loop.installStallDeferral(LateAndBunched.LEVEL.longestPlannedDwellSeconds)
		wireSynchronousDispatcher(env, loop)
		ctx.setMainProcess(loop)
		ctx.run()
		return Run(ctx.lastRunEndTime, errors)
	}

	private fun lateAndBunched(seed: Long) = PlannedArrivals { PlannedEntries.ofLateAndBunched(LateAndBunched(seed)) }

	@Test
	fun `a wait deferred past 180 s that loses its backing stops at a 60 s re-check and names the cycle`() {
		val run = run(lateAndBunched(20L), deferral = true)

		val message = run.errors.single()
		val waited = checkNotNull(WAITED.find(message)) { "no wait length in: $message" }.groupValues[1].toInt()
		assertThat(message, name = "error stop").contains("No train ahead can progress: wait-for cycle")
		assertThat(waited, name = "wait length: deferred past the 180 s horizon").isGreaterThan(180)
		assertThat((waited - 180) % 60, name = "stopped at a 60 s re-check").isEqualTo(0)
	}

	@Test
	fun `without the deferral the same run stops earlier with today's message`() {
		val plain = run(lateAndBunched(20L), deferral = false)
		val deferred = run(lateAndBunched(20L), deferral = true)

		assertThat(plain.errors.single(), name = "error stop").endsWith("The train holds track it cannot leave.")
		assertThat(plain.errors.single(), name = "error stop").contains("after 180 s of waiting")
		assertThat(checkNotNull(deferred.endTime), name = "the deferred run ends later")
			.isGreaterThan(checkNotNull(plain.endTime))
	}

	@Test
	fun `a wait whose trains ahead stop progressing ends the run and names the wait-for cycle`() {
		val run = run(lateAndBunched(13L), deferral = true)

		assertThat(run.errors.single(), name = "error stop").contains("No train ahead can progress: wait-for cycle")
		assertThat(
			run.endTime,
			name = "end second, not before the old stop"
		).isNotNull().isGreaterThan(SEED_13_OLD_STOP - 1.0)
	}

	@Test
	fun `a never-extended train in a timetable run still stops at the same second`() {
		val peak = PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains, ArrivalDisturbance.None) }
		val deferred = run(peak, deferral = true, endTime = PEAK_HORIZON, stallFirstTrain = true)
		val plain = run(peak, deferral = false, endTime = PEAK_HORIZON, stallFirstTrain = true)

		assertThat(deferred.errors.single(), name = "error stop").contains("no route extension")
		assertThat(deferred.errors.single(), name = "error stop").doesNotContain("bound")
		assertThat(deferred.endTime, name = "stop second").isEqualTo(plain.endTime)
	}

	private companion object {
		const val LATE_BUNCHED_HORIZON = 7200L
		const val PEAK_HORIZON = 5400L

		/** The wait length of a stall stop message. */
		val WAITED = Regex("after (\\d+) s of waiting")

		/** The 180 s stop of seed 13 measured on #1642 (PR #1671). */
		const val SEED_13_OLD_STOP = 3318.0
	}
}
