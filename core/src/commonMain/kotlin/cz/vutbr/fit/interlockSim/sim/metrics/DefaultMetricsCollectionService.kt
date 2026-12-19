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
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.context.navigation.OpenContention
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Default implementation of [MetricsCollectionService].
 *
 * Subscribes to [SimulationEnvironment.onBlockEvent] in its [init] block and derives
 * all KPIs from the domain-level [BlockEvent]s without reaching into kDisco internals.
 *
 * ## KPI Derivation
 *
 * | KPI | Source events |
 * |-----|---------------|
 * | Conflicts | [BlockEvent.ReservationConflictDetected], `atRunEnd = false` — one mid-run conflict each |
 * | Unresolved at run end | [BlockEvent.ReservationConflictDetected], `atRunEnd = true` — end-of-run flush (#1280) |
 * | Delay | [BlockEvent.BlockReserved] sets a timer; [BlockEvent.OccupancySet] closes it |
 * | Throughput | [BlockEvent.BlockReleased] when a train's reservation count → 0, **and** the train has had at least one [BlockEvent.OccupancySet] (physically moved) |
 * | Utilization | [BlockEvent.OccupancySet] / [BlockEvent.OccupancyCleared] vs total blocks |
 *
 * ## Listener contract
 *
 * [onSnapshot] listeners are called after every state-modifying [BlockEvent].
 * Exceptions thrown by a listener are caught and logged; remaining listeners
 * and the service's own state update are unaffected.
 *
 * ## Logging
 *
 * The service logs an INFO summary (conflicts, throughput, avgWait, occupied) on each
 * completed journey ([completedTrains] increments) and DEBUG lines for the other state
 * changes, so the metrics stay observable in stdout/log without a GUI (Goal 10). The full
 * snapshot is logged at DEBUG only on an explicit [getSnapshot] call; the snapshot published
 * after every block event and the one [runEndSummary] reads are built without it (Issue #1330).
 *
 * ## History and journeys (Issue #673, Goal 6 SP2)
 *
 * After every handled [BlockEvent] the service publishes the new snapshot: it becomes
 * [latestSnapshot], is appended to [history] and is handed to the listeners — one instance
 * for all three. [TrainJourneyEvent]s (subscribed through [onTrainJourneyEvent]) feed a
 * [JourneyRecorder], read through [journeys]; they publish no snapshot.
 *
 * ## Run-end accounting (Issue #1304, Goal 6 SP6)
 *
 * A [RunEndAccounting] collaborator counts the run-end figures from events and the two expiry totals
 * from the expiry's own counters (Issue #1360), and classifies how the run ended; [runEndSummary]
 * reads it, [recordCapacity] feeds it at wiring time.
 * When the run ends the service keeps the finished [RunRecord] of that moment, read through
 * [runRecord] (Issue #676, Goal 6 SP5).
 *
 * ## Per-train wait and capacity pressure (Issue #1305, Goal 6 SP7)
 *
 * With [MetricGroup.TRAIN_WAIT] on, a [TrainWaitAccounting] collaborator fills the wait figures of
 * [journeys] and samples the capacity pressure into every published snapshot; it also publishes
 * [latestOpenContentions]. With the group off it does not exist.
 *
 * ## Performance row (Issue #1306, Goal 6 SP8)
 *
 * With [MetricGroup.PERFORMANCE] on, a [RunPerformanceAccounting] collaborator counts the
 * `reservePath` calls and the route-search budget stops and takes the wall and simulated seconds from
 * the run's end; the summary and the record carry the result as [RunEndSummary.performance]. With the
 * group off nothing subscribes and the row is `null`.
 *
 * ## Thread safety
 *
 * Not thread-safe, with three exceptions. The service is driven solely by the kDisco event stream —
 * [getSnapshot], [history] and [journeys] are read there or after the run. [latestSnapshot] and
 * [latestOpenContentions] are immutable values behind volatile references, safe from any thread; the
 * why-and-how lives on [MetricsCollectionService.latestSnapshot]. [runRecord] (Issue #676) is an
 * immutable record written once on the simulation thread at run end behind a volatile reference, so the
 * GUI Stop handler on the EDT, which does not join the simulation thread, sees either `null` or the
 * whole record.
 *
 * ## Constructor
 *
 * @param env The simulation environment used to subscribe to block and journey events, and to read
 *   the reservation expiry's totals when the run-end summary is built (Issue #1360).
 *   Pass `null` only in unit tests that drive [handleBlockEvent] directly.
 * @param history Buffer the published snapshots are appended to; defaults to a
 *   [MetricsHistory] with its default caps (Issue #673).
 * @param config The active metric groups; read once here, so fixed for the run. With
 *   [MetricGroup.HISTORY] off nothing is appended to [history]; with [MetricGroup.JOURNEYS] off no
 *   journey records are kept and [journeys] stays empty (Issue #674). The CORE run-end accounting
 *   ([runEndSummary], Issue #1304) still reads the journey events itself. With
 *   [MetricGroup.PERFORMANCE] off the run has no performance row (Issue #1306).
 *
 * @since Issue #672 (Goal 6 SP1)
 */
class DefaultMetricsCollectionService(
	env: SimulationEnvironment? = null,
	private val history: MetricsHistory = MetricsHistory(),
	config: MetricsConfig = MetricsConfig.ALL
) : MetricsCollectionService {
	// ── KPI accumulators ─────────────────────────────────────────────────────

	/** Reservation conflicts detected while the run was live. */
	private var conflictCount: Int = 0

	/** Contentions still open when the run ended, delivered by the end-of-run flush (Issue #1280). */
	private var unresolvedAtRunEndCount: Int = 0

	/** Trains that have fully released all their reserved blocks. */
	private var completedTrains: Int = 0

	/** Cumulative block-reservation wait time (seconds). */
	private var totalWaitSeconds: Double = 0.0

	/** Number of occupancy events (BlockReserved → OccupancySet pairs). */
	private var occupancyEventCount: Int = 0

	/** Blocks currently physically occupied (OccupancySet − OccupancyCleared). */
	private val currentlyOccupied: MutableSet<DynamicTrackBlock> = mutableSetOf()

	/** Simulation time of the most-recently processed event. */
	private var lastEventTime: Double = 0.0

	// ── Per-train / per-block bookkeeping ────────────────────────────────────

	/**
	 * Simulation time at which each block was last reserved, keyed by block.
	 * Used to compute reservation wait time when [BlockEvent.OccupancySet] arrives.
	 */
	private val blockReservedAt: MutableMap<DynamicTrackBlock, Double> = mutableMapOf()

	/**
	 * Number of currently-active reservations per train ID.
	 * Incremented by [BlockEvent.BlockReserved], decremented by [BlockEvent.BlockReleased].
	 * When a train's count drops to zero (and it was previously non-zero), the train
	 * has completed its journey.
	 */
	private val activeReservationCount: MutableMap<String, Int> = mutableMapOf()

	/**
	 * Train IDs that have had at least one [BlockEvent.BlockReserved] event.
	 * Used to distinguish "train completed" (count → 0 after being >0) from
	 * "train never started" (count stays 0).
	 *
	 * Entries are removed when a train is counted as completed (reservation count
	 * drops to zero while the train has physically moved), so the set is bounded
	 * by the number of trains that are active-but-not-yet-finished at any moment.
	 */
	private val knownTrains: MutableSet<String> = mutableSetOf()

	/**
	 * Train IDs that have had at least one [BlockEvent.OccupancySet] event,
	 * i.e. trains that have physically entered at least one block.
	 *
	 * A train whose reserved blocks are reclaimed by the [OrphanReservationSweeper]
	 * without ever moving will never appear here, so it will not be credited as a
	 * completed journey in [onBlockReleased].
	 *
	 * Entries are removed when a train is counted as completed, resetting the
	 * "has moved" flag for any subsequent journey the same train-ID makes.
	 */
	private val movedTrains: MutableSet<String> = mutableSetOf()

	// ── Total block count ─────────────────────────────────────────────────────

	/**
	 * Total track blocks in the railway network, fetched lazily from [env] graph.
	 * Zero until the first call to [getSnapshot] (or until the first event if [env]
	 * is non-null and graph is accessible).
	 */
	private val totalBlocks: Int by lazy {
		env?.getGraph()?.size() ?: 0
	}

	// ── Listeners ────────────────────────────────────────────────────────────

	private val listeners: MutableList<(MetricsSnapshot) -> Unit> = mutableListOf()

	// ── Published state (Issue #673) ─────────────────────────────────────────

	/** Last published snapshot; the one field read across threads (see [latestSnapshot]). */
	@kotlin.concurrent.Volatile
	private var published: MetricsSnapshot = EMPTY_SNAPSHOT

	private val journeyRecorder = JourneyRecorder()

	private val historyEnabled: Boolean = config.isEnabled(MetricGroup.HISTORY)

	private val journeysEnabled: Boolean = config.isEnabled(MetricGroup.JOURNEYS)

	/**
	 * Run-end counters and the end-cause classification (Issue #1304): the CORE group, always on. It
	 * subscribes to the journey events itself, so it works with [MetricGroup.JOURNEYS] off. The expiry
	 * totals it reads from the expiry's own counters (Issue #1360).
	 */
	internal val runEndAccounting =
		RunEndAccounting(
			expiryTotals = { env?.getRoutingServices()?.getExpiryTotalsQuery() },
			// Issue #1589: the route records' renewal figures, from the same reservation service.
			routeRenewals = { env?.getRoutingServices()?.getRouteRenewalStep() }
		)

	/** Per-train wait figures and capacity pressure (Issue #1305): exists only with [MetricGroup.TRAIN_WAIT] on. */
	internal val trainWait: TrainWaitAccounting? =
		if (config.isEnabled(MetricGroup.TRAIN_WAIT)) {
			TrainWaitAccounting { env?.getRoutingServices()?.getContentionQuery() }
		} else {
			null
		}

	/** The performance row (Issue #1306); `null` with [MetricGroup.PERFORMANCE] off. */
	private val performanceAccounting: RunPerformanceAccounting? =
		if (config.isEnabled(MetricGroup.PERFORMANCE)) RunPerformanceAccounting() else null

	/** The run record, filled when the run ends (Issue #676); `null` before. Read across threads. */
	@kotlin.concurrent.Volatile
	private var runRecord: RunRecord? = null

	// ── Subscription ─────────────────────────────────────────────────────────

	init {
		env?.onBlockEvent { event -> handleBlockEvent(event) }
		if (journeysEnabled) env?.onTrainJourneyEvent { event -> handleJourneyEvent(event) }
		// CORE (Issue #1304): subscribed whatever the groups, journey events included.
		env?.let(runEndAccounting::subscribe)
		trainWait?.let { wait -> env?.let(wait::subscribe) }
		// PERFORMANCE (Issue #1306): also before the record, whose RunEnded reads its row.
		performanceAccounting?.let { accounting -> env?.let(accounting::subscribe) }
		// Issue #676: registered after the accounting, so its RunEnded has set the classification.
		env?.onRunEnded { runRecord = runEndSummary().toRunRecord() }
	}

	// ── Interface implementation ──────────────────────────────────────────────

	override fun getSnapshot(): MetricsSnapshot {
		val snapshot = buildSnapshot()
		logger.debug { "Metrics snapshot queried: $snapshot" }
		return snapshot
	}

	/**
	 * The current snapshot, built without a log line (Issue #1330). The per-event [publishSnapshot]
	 * and [runEndSummary] read it here; only an explicit [getSnapshot] call logs "queried".
	 */
	private fun buildSnapshot(): MetricsSnapshot {
		val t = lastEventTime
		val completed = completedTrains
		val throughput = if (t > 0.0) completed / t else 0.0
		val occupied = currentlyOccupied.size
		val total = totalBlocks
		val utilization = if (total > 0) occupied.toDouble() / total else 0.0
		val avgWait = if (occupancyEventCount > 0) totalWaitSeconds / occupancyEventCount else 0.0
		val pressure = trainWait?.pressure() ?: CapacityPressure.NONE

		return MetricsSnapshot(
			time = t,
			conflictCount = conflictCount,
			completedTrains = completed,
			throughput = throughput,
			totalWaitSeconds = totalWaitSeconds,
			averageWaitSeconds = avgWait,
			occupiedBlocks = occupied,
			totalBlocks = total,
			utilization = utilization,
			trainsHoldingReservations = activeReservationCount.size,
			heldBlocks = blockReservedAt.size,
			unresolvedAtRunEndCount = unresolvedAtRunEndCount,
			queuedTrains = pressure.queuedTrains,
			blockedTrains = pressure.blockedTrains,
			openContentions = pressure.openContentions
		)
	}

	override fun reportUnreleasedReservations(): Set<String> {
		val holding = activeReservationCount.keys.toSet()
		if (holding.isNotEmpty()) {
			val trainCount = holding.size
			val reservationCount = blockReservedAt.size
			logger.warn {
				"$trainCount train(s) still hold $reservationCount block reservation(s) at run end — " +
					"${holding.sorted().joinToString(", ")}. This is expected when the run was stopped " +
					"early (manual stop or deadlock) or cut off at its end time with those trains still " +
					"on the network; it is a leak only when every journey had finished, where those " +
					"journeys were never credited and the blocks never returned (see Issue #936)."
			}
		}
		return holding
	}

	override fun onSnapshot(listener: (MetricsSnapshot) -> Unit) {
		listeners += listener
	}

	override fun removeSnapshotListener(listener: (MetricsSnapshot) -> Unit) {
		listeners -= listener
	}

	override fun latestSnapshot(): MetricsSnapshot = published

	override fun history(): MetricsHistory = history

	override fun journeys(): List<TrainJourneyRecord> =
		journeyRecorder.records().let { records -> trainWait?.decorate(records) ?: records }

	override fun latestOpenContentions(): List<OpenContention> = trainWait?.latestOpenContentions().orEmpty()

	override fun runEndSummary(): RunEndSummary =
		runEndAccounting.summary(buildSnapshot(), performanceAccounting?.performance())

	override fun runRecord(): RunRecord? = runRecord

	override fun capacityShownToDispatcher(): Int? = runEndAccounting.capacityShown()

	override fun recordCapacity(
		shownToDispatcher: Int,
		topologyCapacity: Int
	) = runEndAccounting.recordCapacity(shownToDispatcher, topologyCapacity)

	override fun recordThroughRouteCapacity(capacity: ThroughRouteCapacity) =
		runEndAccounting.recordThroughRouteCapacity(capacity)

	override fun recordConflictOverlaps(source: ConflictOverlapSource) = runEndAccounting.recordConflictOverlaps(source)

	override fun hasConflictOverlaps(): Boolean = runEndAccounting.hasConflictOverlaps()

	// ── Internal event handler (internal for test access) ────────────────────

	/**
	 * Process a [BlockEvent] and update the running KPI counters.
	 *
	 * Exposed as `internal` so that unit tests can drive it directly with
	 * synthetic events without needing a full simulation context, mirroring
	 * the [cz.vutbr.fit.interlockSim.sim.collision.DefaultCollisionDetectionService]
	 * precedent.
	 */
	internal fun handleBlockEvent(event: BlockEvent) {
		lastEventTime = event.time
		when (event) {
			is BlockEvent.BlockReserved -> onBlockReserved(event)
			is BlockEvent.BlockReleased -> onBlockReleased(event)
			is BlockEvent.OccupancySet -> onOccupancySet(event)
			is BlockEvent.OccupancyCleared -> onOccupancyCleared(event)
			is BlockEvent.ReservationConflictDetected -> onReservationConflict(event)
		}
		trainWait?.onBlockEvent(event)
		publishSnapshot()
	}

	/**
	 * Feed one [TrainJourneyEvent] to the journey records (Issue #673). `internal` for the
	 * same reason as [handleBlockEvent].
	 */
	internal fun handleJourneyEvent(event: TrainJourneyEvent) {
		if (journeysEnabled) journeyRecorder.record(event)
	}

	// ── Private event handlers ────────────────────────────────────────────────

	private fun onBlockReserved(event: BlockEvent.BlockReserved) {
		knownTrains += event.trainId
		activeReservationCount[event.trainId] = (activeReservationCount[event.trainId] ?: 0) + 1
		blockReservedAt[event.block] = event.time
		logger.debug { "Block reserved: trainId=${event.trainId} block=${event.block} t=${event.time}" }
	}

	private fun onBlockReleased(event: BlockEvent.BlockReleased) {
		val newCount = (activeReservationCount[event.trainId] ?: 1) - 1
		if (newCount <= 0) {
			activeReservationCount.remove(event.trainId)
			// Only credit a completed journey when the train is known (reserved at
			// least one block) AND has physically moved (entered at least one block).
			// This prevents routes reclaimed by the OrphanReservationSweeper — or any
			// other release that fires before the train occupies a block — from being
			// mis-credited as finished journeys.
			if (event.trainId in knownTrains && event.trainId in movedTrains) {
				completedTrains++
				logger.info {
					"Train completed journey: trainId=${event.trainId} t=${event.time} " +
						"totalCompleted=$completedTrains — ${buildSummary()}"
				}
				// Prune both sets so the same event cannot be double-counted on a
				// subsequent orphan-release for the same train ID, and so the sets
				// remain bounded by the number of active-but-unfinished trains.
				knownTrains -= event.trainId
				movedTrains -= event.trainId
			} else if (event.trainId in knownTrains) {
				// The reservation count reached zero but the train never physically
				// moved — stale route reclaimed by sweeper or similar.  Prune the
				// known-trains entry so a future journey for the same ID starts clean.
				knownTrains -= event.trainId
				logger.debug {
					"Orphan route released for non-moving train: trainId=${event.trainId} " +
						"t=${event.time} — not counted as completed journey"
				}
			}
		} else {
			activeReservationCount[event.trainId] = newCount
		}
		blockReservedAt.remove(event.block)
	}

	private fun onOccupancySet(event: BlockEvent.OccupancySet) {
		currentlyOccupied += event.block
		// event.occupant.name is Train.name — the same string used as trainId in
		// BlockReserved / BlockReleased events for the same physical train.
		// Registering it here as a "moved" signal prevents counting orphan routes
		// (reclaimed by OrphanReservationSweeper) that never had OccupancySet events.
		movedTrains += event.occupant.name
		val reservedAt = blockReservedAt[event.block]
		if (reservedAt != null) {
			val wait = (event.time - reservedAt).coerceAtLeast(0.0)
			totalWaitSeconds += wait
			occupancyEventCount++
			logger.debug { "Block occupied: wait=${wait}s t=${event.time}" }
		}
	}

	private fun onOccupancyCleared(event: BlockEvent.OccupancyCleared) {
		currentlyOccupied -= event.block
	}

	private fun onReservationConflict(event: BlockEvent.ReservationConflictDetected) {
		if (event.atRunEnd) {
			onUnresolvedAtRunEnd(event)
			return
		}
		conflictCount++
		logger.warn {
			"Reservation conflict recorded: block=${event.block} " +
				"trainId=${event.trainId} conflictingTrain=${event.conflictingTrainId} " +
				"t=${event.time} totalConflicts=$conflictCount"
		}
	}

	/**
	 * Count a contention the end-of-run flush reported (Issue #1280). Kept out of [conflictCount]:
	 * the train was still waiting for a block another train held when the run stopped, which is the
	 * Issue #612 deadlock/starvation indicator but also ordinary queueing cut off by the end time —
	 * never a double-booking.
	 */
	private fun onUnresolvedAtRunEnd(event: BlockEvent.ReservationConflictDetected) {
		unresolvedAtRunEndCount++
		logger.warn {
			"Contention unresolved at run end: block=${event.block} " +
				"trainId=${event.trainId} waitingFor=${event.conflictingTrainId} " +
				"t=${event.time} totalUnresolvedAtRunEnd=$unresolvedAtRunEndCount"
		}
	}

	// ── Helpers ───────────────────────────────────────────────────────────────

	private fun buildSummary(): String {
		val t = lastEventTime
		val throughput = if (t > 0.0) completedTrains / t else 0.0
		val avgWait = if (occupancyEventCount > 0) totalWaitSeconds / occupancyEventCount else 0.0
		return "conflicts=$conflictCount throughput=${roundTo4dp(throughput)}/s " +
			"avgWait=${roundTo2dp(avgWait)}s " +
			"occupied=${currentlyOccupied.size}/$totalBlocks"
	}

	private fun roundTo4dp(value: Double): String {
		val scaled = kotlin.math.round(value * 10000)
		val whole = scaled / 10000
		val frac = (scaled % 10000).toString().padStart(4, '0')
		return "$whole.$frac"
	}

	private fun roundTo2dp(value: Double): String {
		val scaled = kotlin.math.round(value * 100)
		val whole = scaled / 100
		val frac = (scaled % 100).toString().padStart(2, '0')
		return "$whole.$frac"
	}

	/**
	 * Publish the current snapshot as [latestSnapshot] (one volatile write of an immutable
	 * value), append it to [history], then hand the same instance to the listeners.
	 */
	private fun publishSnapshot() {
		val snapshot = buildSnapshot()
		published = snapshot
		if (historyEnabled) history.add(snapshot)
		notifyListeners(snapshot)
	}

	private fun notifyListeners(snapshot: MetricsSnapshot) {
		if (listeners.isEmpty()) return
		listeners.toList().forEach { listener ->
			try {
				listener(snapshot)
			} catch (e: Throwable) {
				logger.error(e) { "MetricsCollectionService snapshot listener threw; continuing to next listener" }
			}
		}
	}

	private companion object {
		private val logger = KotlinLogging.logger {}

		/** [latestSnapshot] before the first event: every KPI zero. */
		private val EMPTY_SNAPSHOT =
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
}
