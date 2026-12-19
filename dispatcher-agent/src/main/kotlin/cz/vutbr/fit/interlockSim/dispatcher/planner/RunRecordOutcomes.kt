/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.sim.RefusedEntry
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsSnapshot
import cz.vutbr.fit.interlockSim.sim.metrics.OverlapEpisodes
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.sim.metrics.RunStall
import cz.vutbr.fit.interlockSim.sim.metrics.StationTrackUse
import kotlinx.serialization.Serializable

/**
 * The watchdog stall of a persisted run (Issue #676, Goal 6 SP5): `RunStall` in a stable JSON shape.
 *
 * @property cycle Names of the trains in the wait-for cycle, each waiting for the next.
 * @property knot Names of all deadlocked trains, sorted.
 * @property persistedTicks Dispatcher ticks the deadlock persisted.
 * @property simTime Simulation time of the report.
 * @since Issue #676 (Goal 6 SP5)
 */
@Serializable
data class StallOutcome(
	val cycle: List<String>,
	val knot: List<String>,
	val persistedTicks: Long,
	val simTime: Double
)

/**
 * A train still waiting at its InOut on a refused entry route when the run ended (Issue #1457):
 * `RefusedEntry` in a stable JSON shape.
 *
 * @property trainId Name of the refused train.
 * @property inOut Name of the InOut the train waits at.
 * @property kind Why the entry was refused: the `EntryRefusalKind` name (`NON_CONTIGUOUS`: "entry
 *   refused: non-contiguous").
 * @property since Simulation time of the first refusal of the wait.
 * @since Issue #1457 (Goal 9B SP3.2)
 */
@Serializable
data class RefusedEntryOutcome(
	val trainId: String,
	val inOut: String,
	val kind: String,
	val since: Double
)

/**
 * A train that reached a count bound, as the run JSON persists it (`RunRecord.capHits`, schema version 36
 * provisional, Issue #1645): the train's run ordinal `T<n>` and the bound's name (`RetryCap`).
 *
 * @since Issue #1645 (Goal 9B SP13.7)
 */
@Serializable
data class CapHitOutcome(
	val train: String,
	val cap: String
)

/**
 * The capacity of one through route the run's trains used, as the run JSON persists it
 * (`RunRecord.throughRouteCapacityUsed`, schema version 38 provisional, Issue #1640).
 *
 * @since Issue #1640 (Goal 9B SP13.8)
 */
@Serializable
data class ThroughRouteCapacityUseOutcome(
	val passengerStopCapacity: Long,
	val usableCapacity: Long
)

/**
 * One planned stop of the run as the run JSON persists it (`RunRecord.stationTrackUses`, schema version 25,
 * Issue #1590): the train's running number and name, its planned and its used station track.
 *
 * @since Issue #1590 (Goal 9B SP13.2)
 */
@Serializable
data class StationTrackUseOutcome(
	val number: Int,
	val trainId: String,
	val plannedTrack: String,
	val usedTrack: String
)

/**
 * This run record as the persisted [RailwayOutcome]: every figure present, the per-kind maps keyed by
 * enum name (the [DispatcherRunSnapshot] map convention). The performance figures (Issue #1306) are
 * absent when the record has no performance row.
 *
 * @since Issue #676 (Goal 6 SP5)
 */
fun RunRecord.toRailwayOutcome(): RailwayOutcome =
	RailwayOutcome(
		journeysCompleted = journeysCompleted.toLong(),
		trainsEntered = trainsEntered.toLong(),
		trainsExited = trainsExited.toLong(),
		maxConcurrentTrains = maxConcurrentTrains.toLong(),
		blockTransitions = blockTransitions.toLong(),
		conflicts = conflicts.toLong(),
		failedReservations = failedReservations.toLong(),
		unresolvedAtRunEnd = unresolvedAtRunEnd.toLong(),
		wrongExits = wrongExits.toLong(),
		unfinishedJourneys = unfinishedJourneys.toLong(),
		failedReservationsByKind = failedReservationsByKind.byName(),
		entryFailures = entryFailures.toLong(),
		entryFailuresByKind = entryFailuresByKind.byName(),
		stall = stall?.toStallOutcome(),
		expiredHoldingCount = expiredHoldingCount.toLong(),
		expiredTailCount = expiredTailCount.toLong(),
		staleReleaseCount = staleReleaseCount.toLong(),
		partialReleaseCount = partialReleaseCount.toLong(),
		capacityShownToDispatcher = capacityShownToDispatcher?.toLong(),
		topologyCapacity = topologyCapacity?.toLong(),
		endTime = endTime,
		endTimeReached = endTimeReached,
		endClassification = classification,
		wallSeconds = performance?.wallSeconds,
		simulationSeconds = performance?.simulationSeconds,
		realTimeRatio = performance?.realTimeRatio,
		routeSearchBudgetExceeded = performance?.routeSearchBudgetExceeded?.toLong(),
		reservePathCalls = performance?.reservePathCalls?.toLong(),
		refusedEntriesAtRunEnd = refusedEntriesAtRunEnd.map { it.toRefusedEntryOutcome() },
		stationTrackUses = stationTrackUses.map { it.toStationTrackUseOutcome() },
		stationTrackDeviations = stationTrackDeviations.toLong(),
		entryAttemptsByTrain = entryAttemptsByTrain.mapValues { it.value.toLong() },
		capHits = capHits.map { CapHitOutcome(train = it.train, cap = it.cap.name) },
		throughRouteCapacityUsed =
			throughRouteCapacityUsed?.mapValues { (_, use) ->
				ThroughRouteCapacityUseOutcome(use.passengerStopCapacity.toLong(), use.usableCapacity.toLong())
			},
		routeRenewals = routeRenewals.toLong(),
		maxRenewalsOfOneRoute = maxRenewalsOfOneRoute.toLong(),
		longestRenewedRouteUnenteredSeconds = longestRenewedRouteUnenteredSeconds,
		refusedEntryWaits = refusedEntryWaits.toLong(),
		longestRefusedEntryWaitSeconds = longestRefusedEntryWaitSeconds,
		conflictOverlaps =
			conflictOverlaps?.let {
				ConflictOverlapsOutcome(it.notEnforcedRoutePairs.toOutcome(), it.crossingSectionPairs.toOutcome())
			}
	)

/** Issue #1616: one kind of the R40 count, as the run JSON holds it. */
private fun OverlapEpisodes.toOutcome(): OverlapEpisodesOutcome =
	OverlapEpisodesOutcome(episodes.toLong(), longestEpisodeSeconds, episodesByPair.mapValues { it.value.toLong() })

/**
 * The outcome of a run read before it ended, so without a [RunRecord]: the three figures a
 * [MetricsSnapshot] carries, and every other figure absent. The snapshot is the one source safe to read
 * from another thread (`MetricsCollectionService.latestSnapshot`), which is where a GUI stop that has
 * not joined the simulation thread reads it.
 *
 * @since Issue #676 (Goal 6 SP5)
 */
fun MetricsSnapshot.toUnfinishedRunOutcome(): RailwayOutcome =
	RailwayOutcome(
		journeysCompleted = completedTrains.toLong(),
		conflicts = conflictCount.toLong(),
		unresolvedAtRunEnd = unresolvedAtRunEndCount.toLong()
	)

private fun <K : Enum<K>> Map<K, Int>.byName(): Map<String, Long> =
	entries.associate { (kind, count) -> kind.name to count.toLong() }

private fun RefusedEntry.toRefusedEntryOutcome(): RefusedEntryOutcome =
	RefusedEntryOutcome(trainId = trainId, inOut = inOutName, kind = kind.name, since = since)

private fun StationTrackUse.toStationTrackUseOutcome(): StationTrackUseOutcome =
	StationTrackUseOutcome(number = number, trainId = trainId, plannedTrack = plannedTrack, usedTrack = usedTrack)

private fun RunStall.toStallOutcome(): StallOutcome =
	StallOutcome(cycle = cycle, knot = knot.sorted(), persistedTicks = persistedTicks.toLong(), simTime = simTime)
