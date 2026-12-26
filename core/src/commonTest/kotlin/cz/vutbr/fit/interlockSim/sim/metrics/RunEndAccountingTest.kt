/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim.metrics

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.isZero
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventLog
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryTotalsQuery
import cz.vutbr.fit.interlockSim.context.navigation.HeldRoute
import cz.vutbr.fit.interlockSim.context.navigation.RouteRenewalStep
import cz.vutbr.fit.interlockSim.context.navigation.RouteRenewalTotals
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.StationTrackLength
import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity
import cz.vutbr.fit.interlockSim.sim.EntryRefusalKind
import cz.vutbr.fit.interlockSim.sim.FailedReservationKind
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.RefusedEntry
import cz.vutbr.fit.interlockSim.sim.RetryCap
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.RunEnded
import cz.vutbr.fit.interlockSim.sim.SweeperReleaseKind
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import kotlin.test.Test

/**
 * Unit tests for [RunEndAccounting], the run-end counters of the metrics service (Issue #1304,
 * Goal 6 SP6), driven with synthetic events and, for the expiry totals, a [FakeExpiryTotals]
 * view (Issue #1360): no simulation runs.
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
class RunEndAccountingTest {
	/** An [ExpiryTotalsQuery] whose totals the test sets, as the expiry's own counters would stand. */
	private class FakeExpiryTotals : ExpiryTotalsQuery {
		override var expiredHoldingCount: Int = 0
		override var expiredTailCount: Int = 0
		override var wholeHoldingExpiryActs: Int = 0
		override var tailExpiryActs: Int = 0
		override var requestExpiryActs: Int = 0
	}

	private val expiryTotals = FakeExpiryTotals()

	/** The renewal figures the route records report, and the live-route sample times they were asked for. */
	private val renewalsAskedAt = mutableListOf<Double?>()
	private val renewals =
		object : RouteRenewalStep {
			override fun renewRoute(routeId: Long): HeldRoute? = null

			override fun routeRenewalTotals(liveRoutesAt: Double?): RouteRenewalTotals {
				renewalsAskedAt += liveRoutesAt
				return RouteRenewalTotals(4, 3, liveRoutesAt ?: 12.5)
			}
		}
	private val accounting = RunEndAccounting(expiryTotals = { expiryTotals })

	private fun summary(): RunEndSummary = accounting.summary(EMPTY)

	private fun queue(
		train: String,
		entry: String = "A",
		plannedExit: String = "B",
		time: Double = 0.0
	) = accounting.onJourney(TrainJourneyEvent.Queued(train, entry, plannedExit, time))

	private fun admit(
		train: String,
		time: Double = 1.0
	) = accounting.onJourney(TrainJourneyEvent.Admitted(train, time))

	private fun exit(
		train: String,
		exitInOut: String = "B",
		time: Double = 2.0
	) = accounting.onJourney(TrainJourneyEvent.Exited(train, exitInOut, time))

	private fun entryFailure(kind: MultiTrainLoop.EntryFailureKind) =
		RunAccountingEvent.EntryFailed(MultiTrainLoop.EntryFailure("T1", "A", "B", kind, 1, null, 3.0))

	@Test
	fun `nothing recorded gives an all-zero summary with no classification`() {
		val s = summary()

		assertThat(s.trainsEntered).isZero()
		assertThat(s.trainsExited).isZero()
		assertThat(s.maxConcurrentTrains).isZero()
		assertThat(s.blockTransitions).isZero()
		assertThat(s.failedReservations).isZero()
		assertThat(s.failedReservationsByKind).isEmpty()
		assertThat(s.entryFailures).isZero()
		assertThat(s.entryFailuresByKind).isEmpty()
		assertThat(s.stall).isNull()
		assertThat(s.capacityShownToDispatcher).isNull()
		assertThat(s.topologyCapacity).isNull()
		assertThat(s.endTime).isNull()
		assertThat(s.endTimeReached).isFalse()
		assertThat(s.classification).isNull()
	}

	@Test
	fun `queued trains count as entered exits as exited and a different exit as a wrong exit`() {
		queue("T1", plannedExit = "B")
		queue("T2", plannedExit = "A")
		queue("T3", plannedExit = "B")
		admit("T1")
		admit("T2")
		exit("T1", exitInOut = "B")
		exit("T2", exitInOut = "B")

		val s = summary()
		assertThat(s.trainsEntered).isEqualTo(3)
		assertThat(s.trainsExited).isEqualTo(2)
		assertThat(s.wrongExits).isEqualTo(1)
	}

	@Test
	fun `an exit without a queue step is counted but never a wrong exit`() {
		admit("T1")
		exit("T1", exitInOut = "C")

		assertThat(summary().trainsExited).isEqualTo(1)
		assertThat(summary().wrongExits).isZero()
	}

	@Test
	fun `max concurrent is the peak of admitted trains not yet exited`() {
		admit("T1", time = 1.0)
		admit("T2", time = 2.0)
		exit("T1", time = 3.0)
		admit("T3", time = 4.0)
		exit("T2", time = 5.0)
		exit("T3", time = 6.0)

		assertThat(summary().maxConcurrentTrains).isEqualTo(2)
		assertThat(summary().unfinishedJourneys).isZero()
	}

	@Test
	fun `route grants are block transitions and refusals are counted by kind`() {
		accounting.onAccounting(RunAccountingEvent.RouteGranted("T1", 1.0))
		accounting.onAccounting(RunAccountingEvent.RouteGranted("T1", 3.0))
		accounting.onAccounting(RunAccountingEvent.ReservationRefused("T2", FailedReservationKind.ALL_PATHS_BLOCKED, 3.0))
		accounting.onAccounting(RunAccountingEvent.ReservationRefused("T2", FailedReservationKind.ALL_PATHS_BLOCKED, 5.0))
		accounting.onAccounting(RunAccountingEvent.ReservationRefused("T3", FailedReservationKind.CONFLICT, 5.0))

		val s = summary()
		assertThat(s.blockTransitions).isEqualTo(2)
		assertThat(s.failedReservations).isEqualTo(3)
		assertThat(s.failedReservationsByKind).isEqualTo(
			mapOf(FailedReservationKind.ALL_PATHS_BLOCKED to 2, FailedReservationKind.CONFLICT to 1)
		)
	}

	@Test
	fun `entry failures are counted by kind and keep their records`() {
		accounting.onAccounting(entryFailure(MultiTrainLoop.EntryFailureKind.NO_ROUTE))
		accounting.onAccounting(entryFailure(MultiTrainLoop.EntryFailureKind.NO_ROUTE))
		accounting.onAccounting(entryFailure(MultiTrainLoop.EntryFailureKind.UNKNOWN_IN_OUT))

		val s = summary()
		assertThat(s.entryFailures).isEqualTo(3)
		assertThat(s.entryFailuresByKind).isEqualTo(
			mapOf(MultiTrainLoop.EntryFailureKind.NO_ROUTE to 2, MultiTrainLoop.EntryFailureKind.UNKNOWN_IN_OUT to 1)
		)
	}

	@Test
	fun `a stall is kept with its cycle knot ticks and time`() {
		accounting.onAccounting(RunAccountingEvent.Stalled(listOf("T1", "T2"), setOf("T1", "T2", "T3"), 2, 14.0))

		val stall = summary().stall
		assertThat(stall).isNotNull()
		assertThat(stall!!.cycle).isEqualTo(listOf("T1", "T2"))
		assertThat(stall.knot).containsOnly("T1", "T2", "T3")
		assertThat(stall.persistedTicks).isEqualTo(2)
		assertThat(stall.simTime).isEqualTo(14.0)
	}

	@Test
	fun `the expiry totals come from the view even when no expiry event was delivered`() {
		// Issue #1360: a raw subscriber that throws can keep the ReservationExpired event from the
		// metrics; the expiry's own counters still stand, and the summary reads them.
		expiryTotals.expiredHoldingCount = 2
		expiryTotals.expiredTailCount = 1

		val s = summary()
		assertThat(s.expiredHoldingCount).isEqualTo(2)
		assertThat(s.expiredTailCount).isEqualTo(1)
	}

	@Test
	fun `the expiry acts of the counted automatics come from the view by row - Issue 1476`() {
		expiryTotals.wholeHoldingExpiryActs = 3
		expiryTotals.tailExpiryActs = 2
		expiryTotals.requestExpiryActs = 1

		val s = summary()
		assertThat(s.wholeHoldingExpiryActs).isEqualTo(3)
		assertThat(s.tailExpiryActs).isEqualTo(2)
		assertThat(s.requestExpiryActs).isEqualTo(1)
	}

	@Test
	fun `without an expiry view the expiry totals read zero`() {
		val s = RunEndAccounting().summary(EMPTY)

		assertThat(s.expiredHoldingCount).isZero()
		assertThat(s.expiredTailCount).isZero()
		assertThat(s.wholeHoldingExpiryActs).isZero()
		assertThat(s.tailExpiryActs).isZero()
		assertThat(s.requestExpiryActs).isZero()
	}

	@Test
	fun `the renewal figures come from the route records and live routes are sampled only at the run end - Issue 1589`() {
		val withRecords = RunEndAccounting(routeRenewals = { renewals })
		val running = withRecords.summary(EMPTY)
		withRecords.onRunEnded(RunEnded(601.0, endTimeReached = true, wallSeconds = 1.0))
		val ended = withRecords.summary(EMPTY)

		assertThat(renewalsAskedAt, name = "live routes sampled at").containsExactly(null, 601.0)
		assertThat(running.routeRenewals, name = "renewals").isEqualTo(4)
		assertThat(running.maxRenewalsOfOneRoute, name = "max for one route").isEqualTo(3)
		assertThat(running.longestRenewedRouteUnenteredSeconds, name = "longest unentered, running").isEqualTo(12.5)
		assertThat(ended.longestRenewedRouteUnenteredSeconds, name = "longest unentered, ended").isEqualTo(601.0)
		assertThat(ended.toRunRecord()?.routeRenewals, name = "in the run record").isEqualTo(4)
	}

	@Test
	fun `without route records the renewal figures read zero`() {
		val bare = RunEndAccounting().summary(EMPTY)

		assertThat(bare.routeRenewals).isEqualTo(0)
		assertThat(bare.maxRenewalsOfOneRoute).isEqualTo(0)
		assertThat(bare.longestRenewedRouteUnenteredSeconds).isEqualTo(0.0)
	}

	@Test
	fun `sweeper releases are counted by kind`() {
		accounting.onAccounting(RunAccountingEvent.SweeperReleased("T1", SweeperReleaseKind.STALE, 70.0))
		accounting.onAccounting(RunAccountingEvent.SweeperReleased("T1", SweeperReleaseKind.PARTIAL, 72.0))
		accounting.onAccounting(RunAccountingEvent.SweeperReleased("T2", SweeperReleaseKind.PARTIAL, 74.0))

		val s = summary()
		assertThat(s.staleReleaseCount).isEqualTo(1)
		assertThat(s.partialReleaseCount).isEqualTo(2)
	}

	@Test
	fun `no capacity is shown until one is recorded`() {
		assertThat(accounting.capacityShown()).isNull()
	}

	@Test
	fun `capacity shown to the dispatcher is kept next to the topology capacity`() {
		accounting.recordCapacity(shownToDispatcher = 2, topologyCapacity = 4)

		assertThat(summary().capacityShownToDispatcher).isEqualTo(2)
		assertThat(accounting.capacityShown()).isEqualTo(2)
		assertThat(summary().topologyCapacity).isEqualTo(4)
	}

	@Test
	fun `no through-route capacity is written when none was recorded - Issue 1640`() {
		queue("T1", entry = "A", plannedExit = "B")

		assertThat(summary().throughRouteCapacityUsed).isNull()
	}

	@Test
	fun `the through-route capacity of every timetable pair the trains used is kept once by pair - Issue 1640`() {
		accounting.recordThroughRouteCapacity(
			ThroughRouteCapacity.of(
				trainLengthMetres = 40.0,
				stationTracks =
					listOf(StationTrackLength("k1", 100.0, true), StationTrackLength("k2", 100.0, false)),
				reach =
					mapOf(
						RoutePair("B", "A") to listOf("k1"),
						RoutePair("A", "B") to listOf("k1", "k2"),
						RoutePair("A", "A2") to emptyList()
					)
			)
		)
		queue("T1", entry = "B", plannedExit = "A")
		queue("T2", entry = "A", plannedExit = "B")
		queue("T3", entry = "A", plannedExit = "B")
		queue("T4", entry = "A", plannedExit = "A2")
		queue("T5", entry = "X", plannedExit = "Y")

		assertThat(summary().throughRouteCapacityUsed).isEqualTo(
			mapOf(
				"A>A2" to ThroughRouteCapacityUse(passengerStopCapacity = 0, usableCapacity = 0),
				"A>B" to ThroughRouteCapacityUse(passengerStopCapacity = 1, usableCapacity = 2),
				"B>A" to ThroughRouteCapacityUse(passengerStopCapacity = 1, usableCapacity = 1),
				"X>Y" to ThroughRouteCapacityUse(passengerStopCapacity = 0, usableCapacity = 0)
			)
		)
		assertThat(summary().throughRouteCapacityUsed!!.keys.toList(), name = "sorted by key")
			.containsExactly("A>A2", "A>B", "B>A", "X>Y")
	}

	@Test
	fun `the snapshot supplies journeys conflicts and unresolved contentions`() {
		val s =
			accounting.summary(
				EMPTY.copy(completedTrains = 7, conflictCount = 1, unresolvedAtRunEndCount = 3)
			)

		assertThat(s.journeysCompleted).isEqualTo(7)
		assertThat(s.conflicts).isEqualTo(1)
		assertThat(s.unresolvedAtRunEnd).isEqualTo(3)
	}

	/** Issue #1457: the refused entries of the run end reach the summary; none before the run ended. */
	@Test
	fun `the refused entries of the run end are carried into the summary`() {
		val refused = RefusedEntry("T1", "west_entry_1", EntryRefusalKind.NON_CONTIGUOUS, since = 4.0)
		assertThat(summary().refusedEntriesAtRunEnd, "before the run ended").isEmpty()

		accounting.onRunEnded(RunEnded(601.0, endTimeReached = true, wallSeconds = 1.0, refusedEntries = listOf(refused)))

		assertThat(summary().refusedEntriesAtRunEnd).isEqualTo(listOf(refused))
	}

	/**
	 * Issue #1627: a refused entry is a retry, not an error. The run end counts each refused-entry wait once,
	 * from its first refusal, and keeps the longest one; a wait still open at the run end counts up to it.
	 */
	@Test
	fun `refused-entry waits are counted once each with the longest wait`() {
		wait("T1", startedAt = 10.0, endedAt = 25.0)
		accounting.onAccounting(RunAccountingEvent.RefusedEntryWaitStarted("T2", 30.0))
		// A second refusal of the same running wait starts nothing new.
		accounting.onAccounting(RunAccountingEvent.RefusedEntryWaitStarted("T2", 40.0))
		accounting.onAccounting(RunAccountingEvent.RefusedEntryWaitEnded("T2", 50.0))
		// The wait of T2 ended; its refusals have no failed-reservation count of their own.
		assertThat(summary().failedReservations, "a wait is no failed reservation").isEqualTo(0)

		assertThat(summary().refusedEntryWaits).isEqualTo(2)
		assertThat(summary().longestRefusedEntryWaitSeconds).isEqualTo(20.0)
	}

	@Test
	fun `a refused-entry wait still open at the run end counts up to the run end`() {
		wait("T1", startedAt = 0.0, endedAt = 5.0)
		accounting.onAccounting(RunAccountingEvent.RefusedEntryWaitStarted("T2", 500.0))
		assertThat(summary().longestRefusedEntryWaitSeconds, "an open wait is not sampled before the run end")
			.isEqualTo(5.0)

		accounting.onRunEnded(RunEnded(601.0, endTimeReached = true, wallSeconds = 1.0))

		assertThat(summary().refusedEntryWaits).isEqualTo(2)
		assertThat(summary().longestRefusedEntryWaitSeconds).isEqualTo(101.0)
	}

	@Test
	fun `a run without a refused entry records no wait`() {
		accounting.onAccounting(RunAccountingEvent.RefusedEntryWaitEnded("T1", 5.0))
		accounting.onRunEnded(RunEnded(601.0, endTimeReached = true, wallSeconds = 1.0))

		assertThat(summary().refusedEntryWaits).isEqualTo(0)
		assertThat(summary().longestRefusedEntryWaitSeconds).isEqualTo(0.0)
	}

	private fun wait(
		train: String,
		startedAt: Double,
		endedAt: Double
	) {
		accounting.onAccounting(RunAccountingEvent.RefusedEntryWaitStarted(train, startedAt))
		accounting.onAccounting(RunAccountingEvent.RefusedEntryWaitEnded(train, endedAt))
	}

	@Test
	fun `every admitted train exited by the end time is a natural completion`() {
		queue("T1")
		admit("T1")
		exit("T1")
		queue("T2", time = 590.0)
		accounting.onRunEnded(RunEnded(601.0, endTimeReached = true, wallSeconds = 1.0))

		val s = summary()
		assertThat(s.endTime).isEqualTo(601.0)
		assertThat(s.endTimeReached).isTrue()
		assertThat(s.classification).isEqualTo(RunEndClassification.NATURAL_COMPLETION)
	}

	@Test
	fun `an admitted train still on the network at the end time is a cutoff`() {
		admit("T1")
		admit("T2")
		exit("T1")
		accounting.onRunEnded(RunEnded(601.0, endTimeReached = true, wallSeconds = 1.0))

		assertThat(summary().unfinishedJourneys).isEqualTo(1)
		assertThat(summary().classification).isEqualTo(RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS)
	}

	@Test
	fun `a stall wins over everything else`() {
		admit("T1")
		accounting.onAccounting(RunAccountingEvent.Stalled(listOf("T2", "T3"), setOf("T2", "T3"), 2, 9.0))
		accounting.onRunEnded(RunEnded(9.0, endTimeReached = false, wallSeconds = 1.0))

		assertThat(summary().classification).isEqualTo(RunEndClassification.STALLED)
	}

	@Test
	fun `a run that stopped before its end time without a stall terminated early`() {
		admit("T1")
		exit("T1")
		accounting.onRunEnded(RunEnded(42.0, endTimeReached = false, wallSeconds = 1.0))

		assertThat(summary().classification).isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	@Test
	fun `classify follows the order stall end time unfinished journeys`() {
		assertThat(RunEndClassification.classify(stalled = true, endTimeReached = true, unfinishedJourneys = 0))
			.isEqualTo(RunEndClassification.STALLED)
		assertThat(RunEndClassification.classify(stalled = false, endTimeReached = true, unfinishedJourneys = 1))
			.isEqualTo(RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS)
		assertThat(RunEndClassification.classify(stalled = false, endTimeReached = true, unfinishedJourneys = 0))
			.isEqualTo(RunEndClassification.NATURAL_COMPLETION)
		assertThat(RunEndClassification.classify(stalled = false, endTimeReached = false, unfinishedJourneys = 1))
			.isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	private companion object {
		val EMPTY =
			MetricsSnapshot(
				time = 0.0,
				conflictCount = 0,
				completedTrains = 0,
				throughput = 0.0,
				totalWaitSeconds = 0.0,
				averageWaitSeconds = 0.0,
				occupiedBlocks = 0,
				totalBlocks = 0,
				utilization = 0.0
			)
	}

	@Test
	fun `a train admitted twice under one name counts once on the network`() {
		queue("T1")
		admit("T1")
		admit("T1", time = 3.0)

		assertThat(summary().maxConcurrentTrains).isEqualTo(1)
	}

	// ---- Issue #1645: entry attempts per train and cap hits, keyed by the run-local ordinal ----

	private fun attempt(
		train: String,
		time: Double = 1.0
	) = accounting.onAccounting(RunAccountingEvent.EntryAttempted(train, time))

	@Test
	fun `entry attempts are keyed by the queue ordinal in ordinal order`() {
		val names = (1..11).map { "Train #${it + 700}" }
		names.forEach { queue(it) }
		attempt(names[1])
		attempt(names[1])
		attempt(names[10])
		attempt(names[0])

		val attempts = summary().entryAttemptsByTrain

		assertThat(attempts.keys.toList(), name = "keys").isEqualTo((1..11).map { "T$it" })
		assertThat(attempts["T1"]).isEqualTo(1)
		assertThat(attempts["T2"]).isEqualTo(2)
		assertThat(attempts["T11"]).isEqualTo(1)
		assertThat(attempts["T3"], name = "a queued train never tried").isEqualTo(0)
		assertThat(RunEndAccounting.TRAIN_PREFIX, name = "the event log's prefix").isEqualTo(RailwayEventLog.TRAIN_PREFIX)
	}

	@Test
	fun `a clean run has no cap hits`() {
		queue("A")
		attempt("A")

		assertThat(summary().capHits).isEmpty()
	}

	@Test
	fun `cap hits name the train ordinal and the cap in ordinal then cap order`() {
		queue("first")
		queue("second")
		accounting.onAccounting(
			RunAccountingEvent.EntryFailed(
				MultiTrainLoop.EntryFailure(
					"second",
					"A",
					"B",
					MultiTrainLoop.EntryFailureKind.ATTEMPTS_EXHAUSTED,
					2,
					null,
					3.0
				)
			)
		)
		accounting.onAccounting(
			RunAccountingEvent.RetryCapReached("second", RetryCap.MAX_MID_JOURNEY_NO_PATH_RETRIES, 4.0)
		)
		accounting.onAccounting(RunAccountingEvent.RetryCapReached("first", RetryCap.MAX_ORIGIN_NO_PATH_RETRIES, 5.0))
		accounting.onAccounting(entryFailure(MultiTrainLoop.EntryFailureKind.NO_ROUTE))

		assertThat(summary().capHits).containsExactly(
			CapHit("T1", RetryCap.MAX_ORIGIN_NO_PATH_RETRIES),
			CapHit("T2", RetryCap.MAX_ENTRY_ATTEMPTS),
			CapHit("T2", RetryCap.MAX_MID_JOURNEY_NO_PATH_RETRIES)
		)
	}
}
