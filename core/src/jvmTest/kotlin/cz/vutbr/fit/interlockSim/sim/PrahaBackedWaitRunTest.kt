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
import assertk.assertions.endsWith
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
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
import org.slf4j.LoggerFactory

/**
 * The stall deferral of Issues #1675 and #1976 on control runs of the Praha timetable with the synchronous rule-based
 * dispatcher: a wait backed by a train in its planned dwell is not stopped at 180 s, and the run ends 60 s after the
 * wait lost its last support, with the wait-for cycle in the error ([LateAndBunched] seed 20 under this dispatcher, and
 * seed 13), a loop without the deferral keeps the 180 s stop, and a never-extended train in a timetable run (the #943
 * case: its route ahead is free, so nothing backs it) still stops at the same second as without the deferral.
 */
@Tag("integration-test")
class PrahaBackedWaitRunTest : KoinTestBase() {
	private class Run(
		val endTime: Double?,
		val failures: List<Throwable>,
		val warnings: List<String>
	) {
		val errors: List<String> = failures.map { it.message.orEmpty() }

		/** What the one standstill stop of this run carries beside its message. */
		val standstill: StandstillDetails
			get() = checkNotNull((failures.single() as SimulationException).getObject()) as StandstillDetails
	}

	private fun run(
		arrivals: PlannedArrivals,
		deferral: Boolean,
		endTime: Long = LATE_BUNCHED_HORIZON,
		stallFirstTrain: Boolean = false,
		holdEveryTrainNotInAPathWait: Boolean = false
	): Run {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts()
		val errors = mutableListOf<Throwable>()
		val realNav = ctx.getRoutingServices().getTrainNavigationService()
		val nav = if (stallFirstTrain) FirstTrainOwnershipConflict(realNav).navigation else realNav
		val env = NavigationDecoratingContext(ctx, nav) { errors += it }
		val loop = ShuntingLoop(env, endTime, plannedArrivals = arrivals)
		if (deferral) loop.installStallDeferral()
		wireSynchronousDispatcher(env, loop)
		if (holdEveryTrainNotInAPathWait) loop.holdEvaluator = HoldEveryTrainNotInAPathWait(loop)
		ctx.setMainProcess(loop)
		val logger = LoggerFactory.getLogger(Train::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		logger.addAppender(appender)
		try {
			ctx.run()
		} finally {
			logger.detachAppender(appender)
		}
		return Run(ctx.lastRunEndTime, errors, appender.list.map { it.formattedMessage })
	}

	/**
	 * A hold table that reports every approved train as held unless its front waits for a path: every train that could
	 * back a wait is held, while no waiter's own stall horizon is skipped.
	 */
	private class HoldEveryTrainNotInAPathWait(
		private val loop: ShuntingLoop
	) : TrainHoldEvaluator {
		override fun evaluateHolds() = Unit

		override fun heldTrainsWithoutRoute(): List<String> = emptyList()

		override fun isHeld(trainId: String): Boolean =
			loop.getApprovedTrains().any { it.name == trainId && it.frontStand != FrontStand.PATH_WAIT }

		override fun holdEndedAt(trainId: String): Double? = null
	}

	private fun lateAndBunched(seed: Long) = PlannedArrivals { PlannedEntries.ofLateAndBunched(LateAndBunched(seed)) }

	@Test
	fun `a wait past 180 s that loses its backing stops and carries the cycle`() {
		val run = run(lateAndBunched(20L), deferral = true)

		val message = run.errors.single()
		val waited = checkNotNull(WAITED.find(message)) { "no wait length in: $message" }.groupValues[1].toInt()
		assertThat(message, name = "error stop").endsWith("The train holds track it cannot leave.")
		assertThat(run.standstill.cycle, name = "wait-for cycle").isNotNull().isNotEmpty()
		assertThat(run.warnings.last(), name = "the cause in the log")
			.contains("These trains wait for each other: ${run.standstill.cycle?.joinToString()}.")
		assertThat(run.standstill.waitedSeconds, name = "wait length in the details").isEqualTo(waited)
		assertThat(waited, name = "wait length: deferred past the 180 s horizon").isGreaterThan(180)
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
	fun `a wait whose only backers are held stops at 180 s as without the deferral`() {
		val plain = run(lateAndBunched(20L), deferral = false)
		val held = run(lateAndBunched(20L), deferral = true, holdEveryTrainNotInAPathWait = true)

		// The deferral is armed and the wait is unbacked at the horizon: the stop carries the wait-for cycle
		// the graph reports, at the same second the plain (no-deferral) run stopped at.
		assertThat(held.errors.single(), name = "error stop").contains("after 180 s of waiting")
		assertThat(held.standstill.cycle, name = "wait-for cycle").isNotNull().isNotEmpty()
		assertThat(held.endTime, name = "stop second").isEqualTo(plain.endTime)
	}

	@Test
	fun `a wait whose trains ahead stop progressing ends the run and carries the wait-for cycle`() {
		val run = run(lateAndBunched(13L), deferral = true)

		assertThat(run.standstill.cycle, name = "wait-for cycle").isNotNull().isNotEmpty()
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
		assertThat(deferred.standstill.routeFree, name = "a route was free").isEqualTo(true)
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
