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
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.QueuedRouteRenewalScript
import cz.vutbr.fit.interlockSim.dispatcher.testutil.runScriptedThroughQueue
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * A run with only renewals reaches the idle bound (Issue #1589; traffic-simulation-expert ruling 2026-12-08, amending
 * ruling R3 of #1485): a renewal is carried out, but it lets no train move, so it does not restart the idle clock.
 * On the CI twin that arms the trigger ([runScriptedThroughQueue]): a queued train's route is set once, then renewed
 * every 40 s (inside the TTL, so the route stays and nothing expires); the train never moves, and the run still ends
 * by the idle-work trigger. Its run record shows the N renewals and the route's age at the run end.
 */
class RenewalOnlyRunReachesIdleBoundTest : DispatcherKoinTestBase() {
	@Test
	fun `a route renewed N times for a train that never moves still ends the run by the idle-work trigger`() {
		val script = QueuedRouteRenewalScript("renewals-only", renewEveryTicks = RENEW_EVERY_TICKS, firstTrainRuns = false)

		val run =
			runScriptedThroughQueue(
				context = TestFixtures.newShuntingSimulationContext().tracked(),
				planner = script.planner,
				endTime = END_TIME,
				idleBoundSimSeconds = IDLE_BOUND
			)

		assertThat(run.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.DISPATCHER_IDLE)
		assertThat(script.renewalsEmitted, name = "renewals emitted").isGreaterThan(1)
		val outcome = run.snapshot.railwayOutcome
		assertThat(outcome.routeRenewals, name = "renewals in the run record").isEqualTo(script.renewalsEmitted.toLong())
		assertThat(outcome.maxRenewalsOfOneRoute, name = "renewals of the one route")
			.isEqualTo(script.renewalsEmitted.toLong())
		val runEnd = checkNotNull(run.runEndTime) { "the run recorded no end time" }
		assertThat(runEnd, name = "run end").isGreaterThan(IDLE_BOUND)
		assertThat(outcome.longestRenewedRouteUnenteredSeconds, name = "the route's age at the run end")
			.isEqualTo(runEnd - script.setAtSimTime)
		assertThat(run.snapshot.countedAutomatics?.get(CountedAutomatic.EXPIRY_WHOLE_HOLDING.name), name = "C1 expiries")
			.isEqualTo(0L)
	}

	private companion object {
		/** 40 s: inside the 60 s TTL. */
		const val RENEW_EVERY_TICKS = 20L
		const val IDLE_BOUND = 100.0
		const val END_TIME = 600L
	}
}
