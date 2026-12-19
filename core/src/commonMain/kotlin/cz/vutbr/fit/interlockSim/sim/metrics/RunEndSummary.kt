/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim.metrics

import cz.vutbr.fit.interlockSim.sim.FailedReservationKind
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.RefusedEntry
import cz.vutbr.fit.interlockSim.sim.RetryCap

/**
 * The run-end accounting of one run, counted by the metrics service from events alone, for every
 * harness (Issue #1304, Goal 6 SP6) -- no loop getter is read. The figures named like the
 * dispatcher-agent `RailwayOutcome` carry the same meaning, so the run record (SP5) can be built
 * from this value.
 *
 * Mid-run it holds the figures so far, with [classification] and [endTime] `null`; after
 * [cz.vutbr.fit.interlockSim.sim.RunEnded] they are set. Read it on the simulation thread or after
 * the run.
 *
 * @property journeysCompleted `MetricsSnapshot.completedTrains`: trains that released every block
 *   after moving.
 * @property trainsEntered Trains queued at their entry InOut (`TrainJourneyEvent.Queued`), the
 *   loops' `getTrainsEntered`.
 * @property trainsExited Trains whose front left through an InOut (`TrainJourneyEvent.Exited`).
 * @property wrongExits Exits through another InOut than the one the train was queued for
 *   (`ends in wrong out`, Issue #1276).
 * @property maxConcurrentTrains Peak number of trains admitted whose front had not yet reached an exit
 *   InOut. Not an occupancy safety figure: `ShuntingLoop` keeps a train in its approved list until the
 *   train's tail has cleared and its process ended, so this value is at most the loop's
 *   `getMaxConcurrentTrains`.
 * @property blockTransitions Granted reservation requests (`RunAccountingEvent.RouteGranted`).
 * @property conflicts `MetricsSnapshot.conflictCount`: mid-run double-bookings caught.
 * @property failedReservations Refused reservation requests, the sum of [failedReservationsByKind]. It counts
 * attempts: `MultiTrainLoop` reports a refusal on every retry tick, so one waiting train can add many.
 * @property failedReservationsByKind Refused requests per kind; kinds never seen are absent.
 * @property unresolvedAtRunEnd `MetricsSnapshot.unresolvedAtRunEndCount` (Issue #1280).
 * @property entryFailures `MultiTrainLoop` entries given up, the sum of [entryFailuresByKind].
 * @property entryFailuresByKind Entries given up per kind; kinds never seen are absent.
 * @property stall The watchdog stall, or `null` when the run did not stall.
 * @property expiredHoldingCount Kernel expiries of a whole holding (phase 1, Issue #1174).
 * @property expiredTailCount Kernel expiries of an occupying train's tail (phase 2, Issue #1220).
 * @property staleReleaseCount Whole un-travelled routes the orphan sweeper released.
 * @property partialReleaseCount Un-travelled tails the orphan sweeper released.
 * @property capacityShownToDispatcher Admission cap the dispatcher was given; `null` without one.
 * @property topologyCapacity Capacity of the station topology; `null` when not recorded.
 * @property unfinishedJourneys Trains admitted whose front has not (yet) reached an exit InOut. Like
 *   [maxConcurrentTrains] it is not an occupancy figure: a train whose front has left but whose tail is
 *   still on the last block no longer counts here.
 * @property endTime Kernel clock at run end; `null` before the run ended.
 * @property endTimeReached Whether the main loop reached its end time.
 * @property classification How the run ended; `null` before the run ended.
 * @property performance The performance row (Issue #1306, Goal 6 SP8); `null` before the run ended
 *   and whenever [MetricGroup.PERFORMANCE] is off.
 * @property refusedEntriesAtRunEnd Trains still waiting at their InOut on a refused entry route when the
 *   run ended ([cz.vutbr.fit.interlockSim.sim.RunEnded.refusedEntries], Issue #1457); empty before the
 *   run ended and when none waits.
 * @property wholeHoldingExpiryActs Expiry acts of whole holdings on the loop tick (row C1 of the #1475
 *   counted automatics), one per act on its first state-changing call (`ExpiryTotalsQuery`, Issue #1476).
 * @property tailExpiryActs Expiry acts of stalled tails on the loop tick (row C2).
 * @property requestExpiryActs Expiry acts at the top of another train's request (row C3).
 * @property stationTrackUses The planned stops made, in stand order (Issue #1590); empty without a timetable.
 * @property entryAttemptsByTrain The entry attempts each queued train used (Issue #1645), keyed by its ordinal
 *   `T<n>` in queue order, written in that order; 0 for a train never tried.
 * @property capHits The trains that reached a count bound, by ordinal then bound (Issue #1645); empty when none.
 * @property throughRouteCapacityUsed The capacity per through route of each timetable pair the run's trains were
 *   queued for (Issue #1640), keyed `entry>exit` in key order; `null` when no capacity was recorded (`:fast-sim`).
 * @property routeRenewals Route renewals carried out so far (Issue #1589, `RouteRenewalTotals`).
 * @property maxRenewalsOfOneRoute The largest number of renewals one route reached so far (Issue #1589).
 * @property longestRenewedRouteUnenteredSeconds The longest time a renewed route stayed set while its train had not
 *   entered it (Issue #1589); a route still live counts up to the run end, once the run ended.
 * @property refusedEntryWaits Refused-entry waits so far (Issue #1627): one per wait of a train whose entry was
 *   refused for a reason that can pass, counted at its first refusal. A retry, not an error: no failed-reservation
 *   or entry-failure count of its own.
 * @property longestRefusedEntryWaitSeconds The longest refused-entry wait so far, in simulated seconds from its first
 *   refusal (Issue #1627); a wait still open counts up to the run end, once the run ended.
 * @property conflictOverlaps The R40 count so far (Issue #1616); `null` when none was recorded at wiring.
 * @since Issue #1304 (Goal 6 SP6)
 */
data class RunEndSummary(
	val journeysCompleted: Int,
	val trainsEntered: Int,
	val trainsExited: Int,
	val wrongExits: Int,
	val maxConcurrentTrains: Int,
	val blockTransitions: Int,
	val conflicts: Int,
	val failedReservations: Int,
	val failedReservationsByKind: Map<FailedReservationKind, Int>,
	val unresolvedAtRunEnd: Int,
	val entryFailures: Int,
	val entryFailuresByKind: Map<MultiTrainLoop.EntryFailureKind, Int>,
	val stall: RunStall?,
	val expiredHoldingCount: Int,
	val expiredTailCount: Int,
	val staleReleaseCount: Int,
	val partialReleaseCount: Int,
	val capacityShownToDispatcher: Int?,
	val topologyCapacity: Int?,
	val unfinishedJourneys: Int,
	val endTime: Double?,
	val endTimeReached: Boolean,
	val classification: RunEndClassification?,
	val performance: RunPerformance? = null,
	val refusedEntriesAtRunEnd: List<RefusedEntry> = emptyList(),
	val wholeHoldingExpiryActs: Int = 0,
	val tailExpiryActs: Int = 0,
	val requestExpiryActs: Int = 0,
	val stationTrackUses: List<StationTrackUse> = emptyList(),
	val entryAttemptsByTrain: Map<String, Int> = emptyMap(),
	val capHits: List<CapHit> = emptyList(),
	val throughRouteCapacityUsed: Map<String, ThroughRouteCapacityUse>? = null,
	val routeRenewals: Int = 0,
	val maxRenewalsOfOneRoute: Int = 0,
	val longestRenewedRouteUnenteredSeconds: Double = 0.0,
	val refusedEntryWaits: Int = 0,
	val longestRefusedEntryWaitSeconds: Double = 0.0,
	val conflictOverlaps: ConflictOverlapFigures? = null
)

/**
 * The capacity of one through route a run's trains used (Issue #1640): of the station tracks a switch-legal route of
 * the pair reaches, those usable for the run's train length ([usableCapacity]) and those of them with a platform
 * ([passengerStopCapacity]). Next to `topologyCapacity` it reads "4 tracks in the station, 1 for this route".
 *
 * @property passengerStopCapacity usable reachable station tracks with a platform
 * @property usableCapacity all usable reachable station tracks
 * @since Issue #1640 (Goal 9B SP13.8)
 */
data class ThroughRouteCapacityUse(
	val passengerStopCapacity: Int,
	val usableCapacity: Int
)

/**
 * A train that reached a count bound (Issue #1645): named by its run-local ordinal, with the bound.
 *
 * @property train The train's ordinal name in the run (`T<n>`, the naming of `RailwayEventLog.ordinalName`).
 * @property cap The bound it reached.
 * @since Issue #1645 (Goal 9B SP13.7)
 */
data class CapHit(
	val train: String,
	val cap: RetryCap
)

/**
 * One planned stop of a run (Issue #1590): the train, its planned station track and the one it stood on.
 *
 * @property number the train's running number in its timetable
 * @property trainId the run-local train name
 * @property plannedTrack the planned station track
 * @property usedTrack the station track the train stood on
 * @since Issue #1590 (Goal 9B SP13.2)
 */
data class StationTrackUse(
	val number: Int,
	val trainId: String,
	val plannedTrack: String,
	val usedTrack: String
) {
	/** Whether the train stood on another track than its planned one: a deviation. */
	val isDeviation: Boolean get() = usedTrack != plannedTrack
}

/**
 * The deadlock watchdog's report as data (Issue #1304; Goal 9B SP7 demand 4).
 *
 * @property cycle Names of the trains in the wait-for cycle, each waiting for the next.
 * @property knot Names of all deadlocked trains (Issue #1270).
 * @property persistedTicks Dispatcher ticks the deadlock persisted.
 * @property simTime Simulation time of the report.
 * @since Issue #1304 (Goal 6 SP6)
 */
data class RunStall(
	val cycle: List<String>,
	val knot: Set<String>,
	val persistedTicks: Int,
	val simTime: Double
)
