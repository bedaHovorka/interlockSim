/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.sim.EntryRefusalKind
import cz.vutbr.fit.interlockSim.sim.FailedReservationKind
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.RefusedEntry
import cz.vutbr.fit.interlockSim.sim.RetryCap
import cz.vutbr.fit.interlockSim.sim.metrics.CapHit
import cz.vutbr.fit.interlockSim.sim.metrics.ConflictOverlapFigures
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsSnapshot
import cz.vutbr.fit.interlockSim.sim.metrics.OverlapEpisodes
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndSummary
import cz.vutbr.fit.interlockSim.sim.metrics.RunPerformance
import cz.vutbr.fit.interlockSim.sim.metrics.RunStall
import cz.vutbr.fit.interlockSim.sim.metrics.StationTrackUse
import cz.vutbr.fit.interlockSim.sim.metrics.ThroughRouteCapacityUse
import cz.vutbr.fit.interlockSim.sim.metrics.toRunRecord
import org.junit.jupiter.api.Test

/**
 * The persisted [RailwayOutcome] of a run record (Issue #676, Goal 6 SP5): every record figure is
 * carried, and a run that has not ended keeps only the row figures counted so far.
 *
 * @since Issue #676 (Goal 6 SP5)
 */
class RunRecordOutcomesTest {
	private val ended =
		RunEndSummary(
			journeysCompleted = 15,
			trainsEntered = 16,
			trainsExited = 15,
			wrongExits = 1,
			maxConcurrentTrains = 2,
			blockTransitions = 30,
			conflicts = 0,
			failedReservations = 2,
			failedReservationsByKind = mapOf(FailedReservationKind.ALL_PATHS_BLOCKED to 2),
			unresolvedAtRunEnd = 1,
			entryFailures = 1,
			entryFailuresByKind = mapOf(MultiTrainLoop.EntryFailureKind.NO_ROUTE to 1),
			stall = RunStall(listOf("T2", "T1"), setOf("T2", "T1"), persistedTicks = 3, simTime = 120.0),
			expiredHoldingCount = 4,
			expiredTailCount = 5,
			staleReleaseCount = 6,
			partialReleaseCount = 7,
			capacityShownToDispatcher = 2,
			topologyCapacity = 4,
			unfinishedJourneys = 1,
			endTime = 600.0,
			endTimeReached = true,
			classification = RunEndClassification.STALLED
		)

	@Test
	fun `a run record is persisted with every figure`() {
		val outcome = checkNotNull(ended.toRunRecord()).toRailwayOutcome()

		assertThat(outcome).isEqualTo(
			RailwayOutcome(
				journeysCompleted = 15L,
				trainsEntered = 16L,
				trainsExited = 15L,
				maxConcurrentTrains = 2L,
				blockTransitions = 30L,
				conflicts = 0L,
				failedReservations = 2L,
				unresolvedAtRunEnd = 1L,
				wrongExits = 1L,
				unfinishedJourneys = 1L,
				failedReservationsByKind = mapOf("ALL_PATHS_BLOCKED" to 2L),
				entryFailures = 1L,
				entryFailuresByKind = mapOf("NO_ROUTE" to 1L),
				stall = StallOutcome(cycle = listOf("T2", "T1"), knot = listOf("T1", "T2"), persistedTicks = 3L, simTime = 120.0),
				expiredHoldingCount = 4L,
				expiredTailCount = 5L,
				staleReleaseCount = 6L,
				partialReleaseCount = 7L,
				capacityShownToDispatcher = 2L,
				topologyCapacity = 4L,
				endTime = 600.0,
				endTimeReached = true,
				endClassification = RunEndClassification.STALLED,
				refusedEntriesAtRunEnd = emptyList(),
				stationTrackUses = emptyList(),
				stationTrackDeviations = 0L,
				entryAttemptsByTrain = emptyMap(),
				capHits = emptyList(),
				// Issue #1589 (schema version 39): a run without a renewal records zeros.
				routeRenewals = 0L,
				maxRenewalsOfOneRoute = 0L,
				longestRenewedRouteUnenteredSeconds = 0.0,
				// Issue #1627 (schema version 40): a run without a refused entry records zeros.
				refusedEntryWaits = 0L,
				longestRefusedEntryWaitSeconds = 0.0
			)
		)
	}

	/** Issue #1645 (schema version 36, provisional): the entry attempts per train and the cap hits. */
	@Test
	fun `the entry attempts and the cap hits are persisted by train ordinal`() {
		val attempts = linkedMapOf("T1" to 1, "T2" to 4, "T10" to 1)
		val hits = listOf(CapHit("T2", RetryCap.MAX_ENTRY_ATTEMPTS))

		val outcome =
			checkNotNull(ended.copy(entryAttemptsByTrain = attempts, capHits = hits).toRunRecord()).toRailwayOutcome()

		assertThat(outcome.entryAttemptsByTrain).isEqualTo(mapOf("T1" to 1L, "T2" to 4L, "T10" to 1L))
		assertThat(outcome.entryAttemptsByTrain!!.keys.toList()).isEqualTo(listOf("T1", "T2", "T10"))
		assertThat(outcome.capHits).isEqualTo(listOf(CapHitOutcome(train = "T2", cap = "MAX_ENTRY_ATTEMPTS")))
	}

	/** Issue #1645: a file of an older schema has neither key; it reads as not recorded, not refused. */
	@Test
	fun `an older run JSON without the retry cap keys reads them as not recorded`() {
		val outcome =
			kotlinx.serialization.json.Json
				.decodeFromString(RailwayOutcome.serializer(), "{}")

		assertThat(outcome.entryAttemptsByTrain).isEqualTo(null)
		assertThat(outcome.capHits).isEqualTo(null)
	}

	/** Issue #1640 (schema version 38, provisional): the capacity per through route of the timetable pairs used. */
	@Test
	fun `the used through-route capacity is persisted per timetable pair`() {
		val used =
			linkedMapOf(
				"N-Lib-1>S-Vin" to ThroughRouteCapacityUse(passengerStopCapacity = 1, usableCapacity = 2),
				"N-Vys-2>S-Bypass" to ThroughRouteCapacityUse(passengerStopCapacity = 1, usableCapacity = 1)
			)

		val outcome =
			checkNotNull(ended.copy(throughRouteCapacityUsed = used).toRunRecord()).toRailwayOutcome()

		assertThat(outcome.throughRouteCapacityUsed, name = "capacity per pair")
			.isEqualTo(
				linkedMapOf(
					"N-Lib-1>S-Vin" to ThroughRouteCapacityUseOutcome(passengerStopCapacity = 1, usableCapacity = 2),
					"N-Vys-2>S-Bypass" to ThroughRouteCapacityUseOutcome(passengerStopCapacity = 1, usableCapacity = 1)
				)
			)
	}

	/** Issue #1640: a file of an older schema has no capacity key; it reads as not recorded, not refused. */
	@Test
	fun `an older run JSON without the capacity key reads it as not recorded`() {
		val outcome =
			checkNotNull(ended.copy(throughRouteCapacityUsed = null).toRunRecord()).toRailwayOutcome()

		assertThat(outcome.throughRouteCapacityUsed).isEqualTo(null)
	}

	/** Issue #1616 (schema version 53, provisional): the R40 count is persisted per kind, with its pairs. */
	@Test
	fun `the R40 count is persisted per kind with its pairs`() {
		val figures =
			ConflictOverlapFigures(
				notEnforcedRoutePairs = OverlapEpisodes(2, 1.5, mapOf("A→B[]|C→D[]" to 2)),
				crossingSectionPairs = OverlapEpisodes(1, 0.25, mapOf("x|y" to 1))
			)

		val outcome = checkNotNull(ended.copy(conflictOverlaps = figures).toRunRecord()).toRailwayOutcome()

		assertThat(outcome.conflictOverlaps, name = "R40 count").isEqualTo(
			ConflictOverlapsOutcome(
				notEnforcedRoutePairs = OverlapEpisodesOutcome(2L, 1.5, mapOf("A→B[]|C→D[]" to 2L)),
				crossingSectionPairs = OverlapEpisodesOutcome(1L, 0.25, mapOf("x|y" to 1L))
			)
		)
	}

	/** Issue #1616: a run that recorded no count, or a file of an older schema, reads it as not recorded. */
	@Test
	fun `a run without the R40 count reads it as not recorded`() {
		val outcome = checkNotNull(ended.copy(conflictOverlaps = null).toRunRecord()).toRailwayOutcome()

		assertThat(outcome.conflictOverlaps).isNull()
	}

	/** Issue #1590 (schema version 25): the planned stops are persisted per train with the deviation count. */
	@Test
	fun `the planned stops are persisted with planned and used track and the deviations`() {
		val uses = listOf(StationTrackUse(5, "Train #3", "k7", "k7"), StationTrackUse(9, "Train #4", "k1", "k2"))

		val outcome = checkNotNull(ended.copy(stationTrackUses = uses).toRunRecord()).toRailwayOutcome()

		assertThat(outcome.stationTrackUses).isEqualTo(
			listOf(
				StationTrackUseOutcome(number = 5, trainId = "Train #3", plannedTrack = "k7", usedTrack = "k7"),
				StationTrackUseOutcome(number = 9, trainId = "Train #4", plannedTrack = "k1", usedTrack = "k2")
			)
		)
		assertThat(outcome.stationTrackDeviations).isEqualTo(1L)
	}

	/** Issue #1457 (schema version 14): the trains a refused entry kept waiting are persisted by name. */
	@Test
	fun `the refused entries at run end are persisted with train InOut kind and time`() {
		val refused = RefusedEntry("Train #10", "east_exit_1", EntryRefusalKind.NON_CONTIGUOUS, since = 2.0)

		val outcome = checkNotNull(ended.copy(refusedEntriesAtRunEnd = listOf(refused)).toRunRecord()).toRailwayOutcome()

		assertThat(outcome.refusedEntriesAtRunEnd).isEqualTo(
			listOf(RefusedEntryOutcome(trainId = "Train #10", inOut = "east_exit_1", kind = "NON_CONTIGUOUS", since = 2.0))
		)
	}

	@Test
	fun `the performance row is persisted, and absent when the group was off`() {
		val performance =
			RunPerformance(
				wallSeconds = 1.25,
				simulationSeconds = 600.0,
				realTimeRatio = 480.0,
				routeSearchBudgetExceeded = 1,
				reservePathCalls = 32
			)

		val measured = checkNotNull(ended.copy(performance = performance).toRunRecord()).toRailwayOutcome()
		val off = checkNotNull(ended.toRunRecord()).toRailwayOutcome()

		assertThat(measured.wallSeconds, "wall seconds").isEqualTo(1.25)
		assertThat(measured.simulationSeconds, "simulated seconds").isEqualTo(600.0)
		assertThat(measured.realTimeRatio, "ratio").isEqualTo(480.0)
		assertThat(measured.routeSearchBudgetExceeded, "budget stops").isEqualTo(1L)
		assertThat(measured.reservePathCalls, "reservePath calls").isEqualTo(32L)
		assertThat(off.wallSeconds, "wall seconds, group off").isNull()
		assertThat(off.reservePathCalls, "reservePath calls, group off").isNull()
	}

	@Test
	fun `a figure the record did not get stays absent`() {
		val outcome =
			checkNotNull(ended.copy(stall = null, capacityShownToDispatcher = null, topologyCapacity = null).toRunRecord())
				.toRailwayOutcome()

		assertThat(outcome.stall, "stall").isNull()
		assertThat(outcome.capacityShownToDispatcher, "capacity shown").isNull()
		assertThat(outcome.topologyCapacity, "topology capacity").isNull()
	}

	@Test
	fun `a run that has not ended keeps only the figures of the latest snapshot`() {
		val snapshot =
			MetricsSnapshot(
				time = 12.0,
				conflictCount = 3,
				completedTrains = 15,
				throughput = 0.0,
				totalWaitSeconds = 0.0,
				averageWaitSeconds = 0.0,
				occupiedBlocks = 0,
				totalBlocks = 0,
				utilization = 0.0,
				unresolvedAtRunEndCount = 1
			)

		assertThat(snapshot.toUnfinishedRunOutcome()).isEqualTo(
			RailwayOutcome(journeysCompleted = 15L, conflicts = 3L, unresolvedAtRunEnd = 1L)
		)
	}
}
