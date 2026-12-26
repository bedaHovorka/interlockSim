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

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryTotalsQuery
import cz.vutbr.fit.interlockSim.context.navigation.RouteRenewalStep
import cz.vutbr.fit.interlockSim.context.navigation.RouteRenewalTotals
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity
import cz.vutbr.fit.interlockSim.sim.FailedReservationKind
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.RetryCap
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.RunEnded
import cz.vutbr.fit.interlockSim.sim.SweeperReleaseKind
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.onRunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * The run-end counters of [DefaultMetricsCollectionService] (Issue #1304, Goal 6 SP6), kept in a
 * collaborator the service owns so the service itself only delegates.
 *
 * Counts from events: [TrainJourneyEvent]s, [RunAccountingEvent]s and [RunEnded]; the capacity comes
 * through [recordCapacity] at wiring time, before the kernel runs. The two expiry totals are not counted
 * from the `ReservationExpired` events: [summary] reads them from the expiry's own counters through
 * [expiryTotals] (Issue #1360), so a raw subscriber that throws before the metrics' own cannot hide an
 * expiry from the run end.
 * Always on (the CORE metric group): it subscribes for itself and does not depend on the journey
 * records. One instance counts one run: the service is created per simulation context and subscribes once, so
 * it is not reset for a second `run()`. Train names must be unique within a run (the set of trains on the
 * network is keyed by name). Single-threaded, like the service: driven by the simulation thread, read on it or after
 * the run.
 *
 * @param expiryTotals The expiry totals of the run, resolved on each [summary]; `null` when there are
 *   none (a service built without an environment): no expiry ran, so both totals read zero.
 * @param routeRenewals The route records' renewal figures (Issue #1589), resolved on each [summary]; `null` when
 *   there are none: no renewal ran, so the figures read zero. A renewed route still live is sampled at the run end.
 */
internal class RunEndAccounting(
	private val expiryTotals: () -> ExpiryTotalsQuery? = { null },
	private val routeRenewals: () -> RouteRenewalStep? = { null }
) {
	private var trainsEntered = 0
	private var trainsExited = 0
	private var wrongExits = 0
	private var maxConcurrent = 0
	private var blockTransitions = 0
	private var staleReleases = 0
	private var partialReleases = 0
	private var stall: RunStall? = null
	private var capacityShown: Int? = null
	private var topologyCapacity: Int? = null
	private var runEnded: RunEnded? = null

	/** Planned exit per train, from its queue step; read by its exit for the wrong-exit count. */
	private val plannedExits: MutableMap<String, String> = mutableMapOf()

	/** The planned stops made so far, in stand order (Issue #1590). */
	private val stationTrackUses: MutableList<StationTrackUse> = mutableListOf()

	/** Issue #1645: the queue ordinal of each train of the run, 1-based, in queue order. */
	private val ordinals: MutableMap<String, Int> = linkedMapOf()

	/** Issue #1645: entry attempts per train name. */
	private val entryAttempts: MutableMap<String, Int> = mutableMapOf()

	/** Issue #1645: the bounds reached, per train name, in the order they were reached. */
	private val capsReached: MutableList<Pair<String, RetryCap>> = mutableListOf()

	/** Issue #1640: the capacity per through route installed at wiring, or `null` (`:fast-sim`, no wiring). */
	private var throughRouteCapacity: ThroughRouteCapacity? = null

	/** Issue #1640: the timetable pair (entry, planned exit) of every queued train, each once. */
	private val usedTimetablePairs: MutableSet<RoutePair> = mutableSetOf()

	/** Admitted trains that have not exited: the trains on the network. */
	private val onNetwork: MutableSet<String> = mutableSetOf()

	private val failedByKind: MutableMap<FailedReservationKind, Int> = mutableMapOf()

	/** First refusal of each open refused-entry wait (Issue #1627). */
	private val refusedEntryWaitSince: MutableMap<String, Double> = mutableMapOf()
	private var refusedEntryWaits = 0
	private var longestClosedRefusedEntryWait = 0.0
	private val entryFailuresByKind: MutableMap<MultiTrainLoop.EntryFailureKind, Int> = mutableMapOf()

	/** Subscribe every input stream of [env]; call once, before `run()`. */
	fun subscribe(env: SimulationEnvironment) {
		env.onTrainJourneyEvent(::onJourney)
		env.onRunAccountingEvent(::onAccounting)
		env.onRunEnded(::onRunEnded)
	}

	fun onJourney(event: TrainJourneyEvent) {
		when (event) {
			is TrainJourneyEvent.Queued -> {
				trainsEntered++
				ordinals.getOrPut(event.trainId) { ordinals.size + 1 }
				plannedExits[event.trainId] = event.plannedExit
				usedTimetablePairs += RoutePair(event.entryInOut, event.plannedExit)
			}

			is TrainJourneyEvent.Admitted -> {
				onNetwork += event.trainId
				if (onNetwork.size > maxConcurrent) maxConcurrent = onNetwork.size
			}

			is TrainJourneyEvent.Exited -> {
				trainsExited++
				onNetwork -= event.trainId
				val planned = plannedExits.remove(event.trainId)
				if (planned != null && planned != event.actualExitInOut) wrongExits++
			}

			is TrainJourneyEvent.StoodOnStationTrack -> {
				stationTrackUses += StationTrackUse(event.number, event.trainId, event.plannedTrack, event.usedTrack)
			}
		}
	}

	fun onAccounting(event: RunAccountingEvent) {
		when (event) {
			is RunAccountingEvent.RouteGranted -> {
				blockTransitions++
			}

			is RunAccountingEvent.ReservationRefused -> {
				failedByKind.increment(event.kind)
			}

			is RunAccountingEvent.EntryFailed -> {
				entryFailuresByKind.increment(event.failure.kind)
				val name = event.failure.trainName
				if (name != null && event.failure.kind == MultiTrainLoop.EntryFailureKind.ATTEMPTS_EXHAUSTED) {
					capsReached += name to RetryCap.MAX_ENTRY_ATTEMPTS
				}
			}

			is RunAccountingEvent.EntryAttempted -> {
				entryAttempts.increment(event.trainId)
			}

			is RunAccountingEvent.RetryCapReached -> {
				capsReached += event.trainId to event.cap
			}

			is RunAccountingEvent.RefusedEntryWaitStarted -> {
				onRefusedEntryWaitStarted(event)
			}

			is RunAccountingEvent.RefusedEntryWaitEnded -> {
				onRefusedEntryWaitEnded(event)
			}

			is RunAccountingEvent.Stalled -> {
				onStalled(event)
			}

			is RunAccountingEvent.SweeperReleased -> {
				when (event.kind) {
					SweeperReleaseKind.STALE -> staleReleases++
					SweeperReleaseKind.PARTIAL -> partialReleases++
				}
			}

			// Carried to the run end by RunEnded.endTimeReached, which the context derives from it.
			is RunAccountingEvent.EndTimeReached -> {
				Unit
			}

			// Performance facts (Issue #1306): counted by RunPerformanceAccounting, not run-end figures.
			is RunAccountingEvent.ReservePathCalled, is RunAccountingEvent.RouteSearchBudgetExceeded -> {
				Unit
			}
		}
	}

	/** Issue #1627: a wait counts once, from its first refusal; a refusal inside an open wait starts nothing. */
	private fun onRefusedEntryWaitStarted(event: RunAccountingEvent.RefusedEntryWaitStarted) {
		if (event.trainId in refusedEntryWaitSince) return
		refusedEntryWaitSince[event.trainId] = event.time
		refusedEntryWaits++
	}

	private fun onRefusedEntryWaitEnded(event: RunAccountingEvent.RefusedEntryWaitEnded) {
		val since = refusedEntryWaitSince.remove(event.trainId) ?: return
		longestClosedRefusedEntryWait = maxOf(longestClosedRefusedEntryWait, event.time - since)
	}

	/** The longest refused-entry wait; the waits still open are measured up to [runEnd] (`null`: not measured). */
	private fun longestRefusedEntryWait(runEnd: Double?): Double {
		val open = runEnd?.let { end -> refusedEntryWaitSince.values.maxOfOrNull { end - it } } ?: 0.0
		return maxOf(longestClosedRefusedEntryWait, open)
	}

	fun onRunEnded(event: RunEnded) {
		runEnded = event
		val classification = classification(event)
		logger.info {
			"Run ended at t=${event.time}: $classification (end time reached ${event.endTimeReached}, " +
				"$trainsEntered entered, $trainsExited exited, ${onNetwork.size} still on the network, " +
				"stall ${stall != null}) (Issue #1304)"
		}
		// Issue #1457: the run-end residue of refused entries. INFO, not WARN: the worker already logged
		// the one WARNING per train when the wait passed its threshold.
		if (event.refusedEntries.isNotEmpty()) {
			logger.info {
				"Run ended with ${event.refusedEntries.size} train(s) waiting on a refused entry route: " +
					event.refusedEntries.joinToString { it.describe() }
			}
		}
	}

	/** The capacity the dispatcher is given next to the station's topology capacity (Issue #1276). */
	fun recordCapacity(
		shownToDispatcher: Int,
		topologyCapacity: Int
	) {
		capacityShown = shownToDispatcher
		this.topologyCapacity = topologyCapacity
	}

	/**
	 * The capacity per through route of the run (Issue #1640), recorded once at wiring, before the run starts. Without
	 * it the summary's [RunEndSummary.throughRouteCapacityUsed] is `null`.
	 */
	fun recordThroughRouteCapacity(capacity: ThroughRouteCapacity) {
		throughRouteCapacity = capacity
	}

	/** The R40 count of the run (Issue #1616), recorded once at wiring; without it the summary's figures are `null`. */
	private var conflictOverlaps: ConflictOverlapSource? = null

	/** Record the R40 count of the run (Issue #1616), once at wiring, before the run starts. */
	fun recordConflictOverlaps(source: ConflictOverlapSource) {
		conflictOverlaps = source
	}

	/** Whether a count was recorded by [recordConflictOverlaps]. */
	fun hasConflictOverlaps(): Boolean = conflictOverlaps != null

	/**
	 * The capacity recorded by [recordCapacity], or `null`. Written once at wiring time, before the run
	 * starts, so any thread that starts or follows the run reads it without the map copies [summary] makes.
	 */
	fun capacityShown(): Int? = capacityShown

	/**
	 * The figures so far, with the snapshot-owned ones taken from [snapshot] and the performance row,
	 * counted elsewhere (Issue #1306), from [performance].
	 */
	fun summary(
		snapshot: MetricsSnapshot,
		performance: RunPerformance? = null
	): RunEndSummary {
		val ended = runEnded
		val expiries = expiryTotals()
		val renewals = routeRenewals()?.routeRenewalTotals(liveRoutesAt = ended?.time) ?: RouteRenewalTotals.NONE
		return RunEndSummary(
			journeysCompleted = snapshot.completedTrains,
			trainsEntered = trainsEntered,
			trainsExited = trainsExited,
			wrongExits = wrongExits,
			maxConcurrentTrains = maxConcurrent,
			blockTransitions = blockTransitions,
			conflicts = snapshot.conflictCount,
			failedReservations = failedByKind.values.sum(),
			failedReservationsByKind = failedByKind.toMap(),
			unresolvedAtRunEnd = snapshot.unresolvedAtRunEndCount,
			entryFailures = entryFailuresByKind.values.sum(),
			entryFailuresByKind = entryFailuresByKind.toMap(),
			stall = stall,
			expiredHoldingCount = expiries?.expiredHoldingCount ?: 0,
			expiredTailCount = expiries?.expiredTailCount ?: 0,
			staleReleaseCount = staleReleases,
			partialReleaseCount = partialReleases,
			capacityShownToDispatcher = capacityShown,
			topologyCapacity = topologyCapacity,
			unfinishedJourneys = onNetwork.size,
			endTime = ended?.time,
			endTimeReached = ended?.endTimeReached ?: false,
			classification = ended?.let(::classification),
			performance = performance,
			refusedEntriesAtRunEnd = ended?.refusedEntries.orEmpty(),
			wholeHoldingExpiryActs = expiries?.wholeHoldingExpiryActs ?: 0,
			tailExpiryActs = expiries?.tailExpiryActs ?: 0,
			requestExpiryActs = expiries?.requestExpiryActs ?: 0,
			stationTrackUses = stationTrackUses.toList(),
			entryAttemptsByTrain = entryAttemptsByOrdinal(),
			capHits = capHits(),
			throughRouteCapacityUsed = throughRouteCapacityUsed(),
			routeRenewals = renewals.routeRenewals,
			maxRenewalsOfOneRoute = renewals.maxRenewalsOfOneRoute,
			longestRenewedRouteUnenteredSeconds = renewals.longestRenewedRouteUnenteredSeconds,
			refusedEntryWaits = refusedEntryWaits,
			longestRefusedEntryWaitSeconds = longestRefusedEntryWait(ended?.time),
			conflictOverlaps = conflictOverlaps?.figures(liveEpisodesAt = ended?.time)
		)
	}

	/**
	 * Issue #1640: the capacity of each timetable pair the run's trains were queued for, keyed `entry>exit` in key
	 * order; a pair the value does not hold (an InOut it does not know) reads 0/0. `null` without a recorded value.
	 */
	private fun throughRouteCapacityUsed(): Map<String, ThroughRouteCapacityUse>? {
		val capacity = throughRouteCapacity ?: return null
		return usedTimetablePairs
			.associate { pair ->
				val figures = capacity.pairOf(pair.fromName, pair.toName)
				"${pair.fromName}$PAIR_SEPARATOR${pair.toName}" to
					ThroughRouteCapacityUse(figures?.passengerStopCapacity ?: 0, figures?.usableCapacity ?: 0)
			}.entries
			.sortedBy { it.key }
			.associate { it.key to it.value }
	}

	/** Issue #1645: every queued train by its ordinal `T<n>`, in queue order, with its attempts (0 if never tried). */
	private fun entryAttemptsByOrdinal(): Map<String, Int> =
		ordinals.entries
			.associate { (name, ordinal) -> ordinalName(ordinal) to (entryAttempts[name] ?: 0) }

	/** Issue #1645: the bounds reached, by train ordinal then bound, each once. */
	private fun capHits(): List<CapHit> =
		capsReached
			.distinct()
			.sortedWith(compareBy({ ordinals[it.first] ?: Int.MAX_VALUE }, { it.second.ordinal }))
			.map { (name, cap) -> CapHit(ordinals[name]?.let(::ordinalName) ?: "?$name", cap) }

	/** The ordinal name of `RailwayEventLog.ordinalName` (Issue #1482), so the run JSON and the event log agree. */
	private fun ordinalName(ordinal: Int): String = "$TRAIN_PREFIX$ordinal"

	private fun classification(ended: RunEnded): RunEndClassification =
		RunEndClassification.classify(
			stalled = stall != null,
			endTimeReached = ended.endTimeReached,
			unfinishedJourneys = onNetwork.size
		)

	private fun onStalled(event: RunAccountingEvent.Stalled) {
		// The watchdog reports once and then stops the run; keep the first report if ever a second came.
		if (stall == null) stall = RunStall(event.cycle, event.knot, event.persistedTicks, event.time)
	}

	private fun <K> MutableMap<K, Int>.increment(key: K) {
		this[key] = (this[key] ?: 0) + 1
	}

	internal companion object {
		private val logger = KotlinLogging.logger {}

		/** The prefix of an ordinal train name; equal to `RailwayEventLog.TRAIN_PREFIX` (a test pins it). */
		internal const val TRAIN_PREFIX: String = "T"

		/** Issue #1640: the separator of an `entry>exit` key of [RunEndSummary.throughRouteCapacityUsed]. */
		internal const val PAIR_SEPARATOR: String = ">"
	}
}
