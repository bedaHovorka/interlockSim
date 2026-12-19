/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.HeldRoute
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.separatorLabel
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.Train
import cz.vutbr.fit.interlockSim.sim.separatorAspect
import cz.vutbr.fit.interlockSim.sim.separatorName
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.cellsOfType
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import cz.vutbr.fit.interlockSim.util.indexByNonBlankName
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import cz.vutbr.fit.interlockSim.util.switchesByStableName

/**
 * Simulation-backed implementation of [NetworkPerceptionPort].
 *
 * Reads the current state of the railway network from the provided
 * [SimulationEnvironment] and a live list of active [Train] objects, and returns
 * immutable snapshots of the observed state.
 *
 * ## Data sources
 *
 * - **Signal aspects** — derived by scanning the [SimulationEnvironment]'s grid for
 *   [DynamicRailSemaphore] cells (same O(cols×rows) scan the animation controller
 *   performs once at startup; `defaultSemaphores` is a cached list built at
 *   construction time).
 * - **Block occupancies** — derived by iterating the graph edges (all
 *   [DynamicTrackBlock] instances) from the simulation environment's graph.
 * - **Switches** (Issue #1468) — every [DynamicRailSwitch] cell, scanned once at construction
 *   with its grid position; position and lock are read live from the switch, the owning train from
 *   [PathReservationRegistry.getSwitchOwner] of the context's scope.
 * - **Open contentions** — read from `RoutingServices.getContentionQuery()` at capture
 *   time and mapped to values (Issue #1470); see [captureSnapshot].
 * - **Routes and signal clearances** (Issue #1469) — [PathReservationRegistry.heldRoutes] of the
 *   context's scope and `PathReservationService.signalClearedFor` per semaphore, read at capture time
 *   and mapped to values.
 * - **Train positions and timetables** — derived from the [activeTrains] supplier,
 *   which must provide the list of currently approved, running trains at the moment
 *   of each query.  Trains in the unapproved queue are intentionally excluded
 *   (they have no position/timetable information yet).
 *
 * ## Usage in dispatcher loop
 *
 * The standard wiring pattern (see SP0.4 Issue #543) is:
 * ```kotlin
 * val perceptionPort = DefaultNetworkPerceptionPort(
 *     env = simulationEnvironment,
 *     activeTrains = { approvedTrains }  // lambda captures the live list
 * )
 * ```
 *
 * ## Thread-safety
 *
 * The kDisco simulation kernel runs on its own single thread; both the
 * [SimulationEnvironment] state and the [activeTrains] list are mutated by that
 * thread without synchronisation. [captureSnapshot] and the `allXxx()` /
 * single-query methods read that live state and **must** be called on the kDisco
 * thread.
 *
 * [snapshot] is the exception: it reads only a `@Volatile` reference to the most
 * recent snapshot published by [captureSnapshot], so it is safe to call from any
 * thread (including the SP0.10 drive-loop driver) — it never blocks or interrupts
 * the kDisco kernel and never throws. Before the first [captureSnapshot] it returns
 * [SimulationSnapshot.EMPTY].
 *
 * @param env The simulation environment to read semaphore and block state from.
 * @param activeTrains A supplier that returns the list of currently active (approved
 *   and running) trains.  Called on every query that needs train data.
 *
 * @see NetworkPerceptionPort
 * @since Issue #541 (SP0.2 — Goal 10 sensor ports)
 */
class DefaultNetworkPerceptionPort(
	private val env: SimulationEnvironment,
	private val activeTrains: () -> List<Train>
) : NetworkPerceptionPort {
	// ── Semaphore cache built once at construction ────────────────────────

	/**
	 * Ordered snapshot of all [DynamicRailSemaphore] cells in the network.
	 *
	 * Built once during construction by scanning the grid — the same O(cols×rows)
	 * scan used by the animation controller.  Semaphores are stable for the lifetime
	 * of a simulation context (no cells are added or removed at runtime).
	 */
	private val semaphoreCache: List<DynamicRailSemaphore> = buildSemaphoreCache()

	/**
	 * Index from semaphore name → [DynamicRailSemaphore] for O(1) name-based lookup.
	 * Built from [semaphoreCache]; unnamed semaphores are excluded from the index.
	 */
	private val semaphoreByName: Map<String, DynamicRailSemaphore> =
		semaphoreCache.indexByNonBlankName { it.name }

	// ── Switch cache built once at construction (Issue #1468) ─────────────

	/**
	 * Every [DynamicRailSwitch] cell with its stable name, in grid scan order ([switchesByStableName]):
	 * the XML name, or for a blank name (a context built in code) the generated `SW_<x>_<y>` of its grid
	 * position, so a [SwitchReading.name] is never blank. A fallback-generated name that meets the
	 * name of another NodeCell never reaches this cache: the context rejects such a network when it
	 * is made (`DefaultSimulationContext.fromEditingContext`, Issue #1534). Cells are stable for the
	 * lifetime of a context, like [semaphoreCache].
	 */
	private val switchCache: List<Pair<String, DynamicRailSwitch>> = env.getRailWayNetGrid().switchesByStableName()

	/**
	 * The owning-train lookup, [PathReservationRegistry.getSwitchOwner] of the context's scope (the
	 * same registry instance the reservation service writes). Resolved on the first switch reading,
	 * on the simulation thread. A [SimulationContext] without the registry fails loudly: reporting
	 * every lock without an owner would look like orphan locks to a planner. Only an environment that
	 * is not a [SimulationContext] (a test stub) has no registry and reports no owners.
	 */
	private val switchOwner: (DynamicRailSwitch) -> String? by lazy {
		when (val context = env) {
			is SimulationContext -> context.scope.get<PathReservationRegistry>()::getSwitchOwner
			else -> { _ -> null }
		}
	}

	/**
	 * The live route records, [PathReservationRegistry.heldRoutes] of the context's scope (Issue #1469),
	 * resolved like [switchOwner] on the first capture, on the simulation thread. An environment that is
	 * not a [SimulationContext] (a test stub) has no registry and reports no routes.
	 */
	private val heldRoutes: () -> List<HeldRoute> by lazy {
		when (val context = env) {
			is SimulationContext -> context.scope.get<PathReservationRegistry>()::heldRoutes
			else -> { -> emptyList() }
		}
	}

	// ── Block cache built once at construction ─────────────────────────────

	/**
	 * All [DynamicTrackBlock] edges in the network, read once from the simulation
	 * graph during construction.  The graph edges are stable for the lifetime of a
	 * simulation context — blocks are not added or removed at runtime — so, like
	 * [semaphoreCache], this list is built once and never invalidated.  Live state
	 * (occupancy, train id) is read on cached references at query time in
	 * [DynamicTrackBlock.toReading].
	 *
	 * Note: [blockById] is keyed by [blockId], which falls back to `"unknown"` for
	 * blocks that have neither an explicit name nor named endpoint separators.
	 * Two such blocks would collide on the same id and one would shadow the other
	 * in [blockById].  This is an edge case that the bundled `vyhybna.xml` fixture
	 * does not exercise (all blocks there are named); callers needing unambiguous
	 * lookup should rely on explicitly named blocks.
	 */
	private val blockCache: List<DynamicTrackBlock> =
		env
			.getGraph()
			.values()
			.filterIsInstance<DynamicTrackBlock>()
			.toList()

	/**
	 * Index from [blockId] → [DynamicTrackBlock] for O(1) name-based lookup, built
	 * from [blockCache].  Mirrors [semaphoreByName].
	 */
	private val blockById: Map<String, DynamicTrackBlock> =
		blockCache.associateBy { blockId(it) }

	/**
	 * The unique grid id of every block ([BlockOccupancyReading.sectionId], Issue #1473), built once:
	 * the graph's end points never change within a context, unlike [blockId], which changes when
	 * `Station.applyBlockNames` runs and is therefore derived per reading.
	 */
	private val sectionIdByBlock: Map<DynamicTrackBlock, String> = sectionIdsOf(env)

	// ── Block helper ──────────────────────────────────────────────────────

	/**
	 * All dynamic track blocks in the network, served from the construction-time
	 * [blockCache] (see its KDoc for the stability rationale).
	 */
	private fun allBlocks(): Collection<DynamicTrackBlock> = blockCache

	/**
	 * Derives a stable, human-readable identifier for a [DynamicTrackBlock].
	 *
	 * Prefers the block's explicit name (set in XML or by [ShuntingLoop]).
	 * Falls back to a `"sep1-sep2"` label built from the sorted names of the
	 * block's two endpoint separators.  Returns `"unknown"` only when no name
	 * is available from any source.
	 */
	private fun blockId(block: DynamicTrackBlock): String = BlockIdentity.stableBlockId(block)

	// ── Train helper ──────────────────────────────────────────────────────

	/**
	 * Name of the track section containing the train's front, or `null` if the
	 * train's front has not yet entered a section.  Uses the block's name field with
	 * the same fallback label logic as [blockId].
	 */
	private fun frontSectionName(train: Train): String? {
		val section = train.frontSection ?: return null
		val block = section.getTrackBlock() as? DynamicTrackBlock ?: return null
		return blockId(block)
	}

	// ── NetworkPerceptionPort — signal aspects ────────────────────────────

	override fun signalAspect(semaphoreName: String): SemaphoreReading? {
		val sem = semaphoreByName[semaphoreName] ?: return null
		return sem.toReading()
	}

	override fun allSignalAspects(): List<SemaphoreReading> = semaphoreCache.map { sem -> sem.toReading() }

	/**
	 * Converts a [DynamicRailSemaphore] to an immutable [SemaphoreReading] snapshot.
	 *
	 * Populates [SemaphoreReading.authorizedFrom] and [SemaphoreReading.authorizedTo] with the
	 * **actual reservation direction** the current proceed aspect was cleared for, via
	 * [DynamicRailSemaphore.authorizedDirection]. This is the segments the reservation flow
	 * recorded in [DynamicRailSemaphore.setUpSpeed], so consumers (in particular the LLM
	 * dispatcher's `all_signal_aspects` tool) learn the real authorized direction rather than the
	 * semaphore's static forward — which matters when a route is reserved for the reverse
	 * direction (the vyhybna.xml shunting loop runs both A→B and B→A).
	 *
	 * When the signal is [Signal.STOP] nothing is authorized; both direction fields are `null`.
	 * A proceed aspect set by a direct `signal =` write that bypassed [DynamicRailSemaphore.setUpSpeed]
	 * (entry/facing signals cleared outside the reservation flow) defaults to the canonical
	 * forward direction inside [DynamicRailSemaphore.authorizedDirection].
	 *
	 * @since Issue #812 (direction-aware signal display)
	 */
	private fun DynamicRailSemaphore.toReading(): SemaphoreReading {
		val (from, to) = authorizedDirection()
		return SemaphoreReading(
			name = name,
			signal = signal,
			authorizedFrom = from?.name,
			authorizedTo = to?.name
		)
	}

	// ── NetworkPerceptionPort — block occupancies ─────────────────────────

	override fun blockOccupancy(blockId: String): BlockOccupancyReading? {
		val block = blockById[blockId] ?: return null
		return block.toReading()
	}

	override fun allBlockOccupancies(): List<BlockOccupancyReading> = allBlocks().map { it.toReading() }

	private fun DynamicTrackBlock.toReading(): BlockOccupancyReading =
		BlockOccupancyReading(
			blockId = blockId(this),
			state = getState(),
			trainId =
				when (getState()) {
					TrackFacility.State.FREE -> null
					TrackFacility.State.RESERVED -> trainName
					TrackFacility.State.OCCUPIED -> occupant?.name ?: trainName
				},
			sectionId = sectionIdByBlock[this].orEmpty()
		)

	// ── Switches (Issue #1468) ────────────────────────────────────────────

	/**
	 * The [SwitchReading] of every switch, read live on the simulation thread: values only, so no
	 * [DynamicRailSwitch] leaves the thread (#1467 spec §2).
	 */
	private fun allSwitchReadings(): List<SwitchReading> =
		switchCache.map { (name, switch) ->
			SwitchReading(name = name, conf = switch.conf, locked = switch.locked, ownerTrainId = switchOwner(switch))
		}

	// ── NetworkPerceptionPort — train positions ───────────────────────────

	override fun trainPosition(trainId: String): TrainPositionReading? {
		val train = activeTrains().firstOrNull { it.name == trainId } ?: return null
		return train.toPositionReading()
	}

	override fun allTrainPositions(): List<TrainPositionReading> = activeTrains().map { it.toPositionReading() }

	private fun Train.toPositionReading(): TrainPositionReading =
		TrainPositionReading(
			trainId = name,
			velocity = getVelocity(),
			acceleration = getAcceleration(),
			totalDistance = totalDistance,
			frontSectionName = frontSectionName(this),
			length = trainLength,
			state = motionState(this)
		)

	/**
	 * Issue #1472: the [TrainMotionState] of [train], in the order [TrainMotionState] documents.
	 * Read on the simulation thread with the rest of the reading, so it belongs to the same instant.
	 */
	private fun motionState(train: Train): TrainMotionState =
		when {
			train.frontSection == null -> TrainMotionState.NOT_ENTERED
			train.isStationDwelling -> TrainMotionState.STATION_DWELL
			train.getVelocity() == 0.0 -> TrainMotionState.STANDING
			else -> TrainMotionState.MOVING
		}

	// ── NetworkPerceptionPort — train timetables ──────────────────────────

	override fun trainTimetable(trainId: String): TimetableReading? {
		val train = activeTrains().firstOrNull { it.name == trainId } ?: return null
		return train.toTimetableReading()
	}

	override fun allTrainTimetables(): List<TimetableReading> = activeTrains().map { it.toTimetableReading() }

	private fun Train.toTimetableReading(): TimetableReading =
		TimetableReading(
			trainId = name,
			originInOutName = timetableOriginName,
			destinationInOutName = timetableDestinationName,
			scheduledDepartureTime = scheduledDepartureTime,
			scheduledArrivalTime = scheduledArrivalTime
		)

	// ── NetworkPerceptionPort — train perception (SP2a.1) ─────────────────

	override fun trainPerception(trainId: String): TrainPerceptionReading? {
		val train = activeTrains().firstOrNull { it.name == trainId } ?: return null
		return train.toPerceptionReading()
	}

	override fun allTrainPerceptions(): List<TrainPerceptionReading> = activeTrains().map { it.toPerceptionReading() }

	private fun Train.toPerceptionReading(): TrainPerceptionReading {
		// Read the immediate next semaphore once (M1) and derive the second signal from it, so
		// the shared separatorName/separatorAspect mapping runs on at most one nextSemaphore()
		// call per capture instead of once per facet.
		val firstSep = nextSemaphore()
		val secondSep = secondSemaphoreAhead(firstSep)
		return TrainPerceptionReading(
			trainId = name,
			signalAheadName = separatorName(firstSep),
			signalAheadAspect = separatorAspect(firstSep),
			distanceToSignalAheadMetres = distanceToSignalAhead(firstSep),
			currentSpeedLimitMps = currentSpeedLimitMps,
			velocity = getVelocity(),
			acceleration = getAcceleration(),
			totalDistance = totalDistance,
			frontSectionName = frontSectionName(this),
			destinationInOutName = timetableDestinationName,
			scheduledArrivalTime = scheduledArrivalTime,
			isDwelling = isDwelling,
			nextSignalAheadName = separatorName(secondSep),
			nextSignalAheadAspect = separatorAspect(secondSep),
			isStationDwelling = isStationDwelling
		)
	}

	// ── Open contentions (Issue #1470) ────────────────────────────────────

	/**
	 * Every open blocked-path contention as a [ContentionReading], in the order
	 * `ContentionQuery.openContentions` reports them (Issue #1470, Goal 9B SP4.4).
	 *
	 * Reads `RoutingServices.getContentionQuery()` once, on the simulation thread like every other
	 * facet; the query is read-only, so the capture changes no tracking and emits no event. The live
	 * `OpenContention.block` never leaves this method: it is mapped to its
	 * [BlockOccupancyReading.sectionId] through [sectionIdByBlock], the same table the [blocks][SimulationSnapshot.blocks]
	 * facet uses, so the two facets join by section id.
	 *
	 * @throws IllegalStateException if a contention names a block outside the network graph: it has
	 *   no section id, and a blank one would silently break the join.
	 */
	private fun allContentions(): List<ContentionReading> =
		env.getRoutingServices().getContentionQuery().openContentions().map { contention ->
			ContentionReading(
				waitingTrainId = contention.trainId,
				sectionId =
					checkNotNull(sectionIdByBlock[contention.block]) {
						"Open contention of train ${contention.trainId} is on block " +
							"${blockId(contention.block)}, which is not in this network's graph and has no section id"
					},
				ownerTrainId = contention.owner,
				sinceSimTime = contention.since
			)
		}

	// ── Routes and signal clearances (Issue #1469) ────────────────────────

	/**
	 * Every live route as a [RouteReading], in route id order (Issue #1469). The live separators and
	 * blocks never leave this method: blocks map to their section id through [sectionIdByBlock], the
	 * table of the [blocks][SimulationSnapshot.blocks] facet, separators to their name.
	 *
	 * @throws IllegalStateException if a route holds a block outside the network graph
	 */
	private fun allRoutes(): List<RouteReading> {
		// Issue #1249: one deadline per owner, read once per capture.
		val routes = heldRoutes()
		if (routes.isEmpty()) return emptyList()
		val deadlines = env.getRoutingServices().getExpiryDeadlineQuery()
		val deadlineByOwner = routes.map { it.trainId }.distinct().associateWith(deadlines::expiresAt)
		return routes.map { route ->
			RouteReading(
				routeId = RouteIds.format(route.id),
				trainId = route.trainId,
				fromName = separatorLabel(route.from),
				toName = separatorLabel(route.to),
				sectionIds =
					route.blocks.map { block ->
						checkNotNull(sectionIdByBlock[block]) {
							"Route ${RouteIds.format(route.id)} of train ${route.trainId} holds block " +
								"${blockId(block)}, which is not in this network's graph and has no section id"
						}
					},
				entered = route.entered,
				innerPointNames = innerPointNames(route.blocks),
				setAtSimTime = route.setAtSimTime,
				renewals = route.renewals,
				expiresAtSimTime = deadlineByOwner[route.trainId]
			)
		}
	}

	/**
	 * The names of the points between consecutive [blocks] of a route, in path order (Issue #1483): the shared
	 * end of each pair, by [separatorName]; unnamed points are left out.
	 */
	private fun innerPointNames(blocks: List<DynamicTrackBlock>): List<String> =
		blocks.zipWithNext().mapNotNull { (current, next) ->
			current.ends().firstOrNull { it in next.ends() }?.let(::separatorName)
		}

	/**
	 * The train each semaphore's proceed aspect is cleared for, in [semaphoreCache] order (Issue #1469):
	 * a per-semaphore read of `PathReservationService.signalClearedFor`, so the ledger never leaves the
	 * kernel. A semaphore at STOP or with an unowned proceed aspect has no entry.
	 */
	private fun allSignalClearances(): List<SignalClearanceReading> {
		val pathService = env.getRoutingServices().getPathReservationService()
		return semaphoreCache.mapNotNull { sem ->
			pathService.signalClearedFor(sem)?.let { SignalClearanceReading(sem.name, it) }
		}
	}

	// ── Full snapshot ─────────────────────────────────────────────────────

	/**
	 * The most recent snapshot published by [captureSnapshot], or `null` before the
	 * first on-thread capture.
	 *
	 * `@Volatile` so an off-thread [snapshot] caller (the SP0.10 drive-loop driver)
	 * observes the latest published reference without locking; the published
	 * [SimulationSnapshot] is itself immutable, so once a reference is seen it is safe
	 * to read concurrently. Written only from [captureSnapshot] on the kDisco thread.
	 */
	@kotlin.concurrent.Volatile
	private var latestCaptured: SimulationSnapshot? = null

	/**
	 * Returns the most recent snapshot captured on the kDisco thread, safe to call
	 * from any thread (see [NetworkPerceptionPort.snapshot]).
	 *
	 * This is the **off-thread-safe** accessor: it reads only [latestCaptured] and
	 * never touches live simulation state, so it cannot block or interrupt the kDisco
	 * kernel and cannot throw. Before the first [captureSnapshot] it returns
	 * [SimulationSnapshot.EMPTY].
	 */
	override fun snapshot(): SimulationSnapshot = latestCaptured ?: SimulationSnapshot.EMPTY

	/**
	 * Captures a fresh, consistent [SimulationSnapshot] of the complete observable
	 * network state on the kDisco thread and publishes it to [latestCaptured].
	 *
	 * ## Eager capture policy
	 *
	 * Every facet is materialized here, on the simulation thread. Do not make an
	 * individual facet lazy: [snapshot] is consumed off-thread, where resolving a
	 * lazy value could read mutable simulation state. (The lazy lookup maps inside
	 * [SimulationSnapshot] are fine: they derive only from the already-captured lists.)
	 * The rule-based dispatcher only needs train-count data, but the dispatcher
	 * observation used to diagnose Issue #893 consumes signals, blocks, and train
	 * perceptions. The Issue #751 benchmark measured this complete capture at 0.36 ms
	 * (0.1% of a 342 ms `shuntingLoop 300` run), so retaining the complete, thread-safe
	 * snapshot is intentional.
	 *
	 * Calls each `allXxx()` bulk query in sequence, then samples the switches (Issue #1468), reads
	 * the open contentions (Issue #1470) and, last, the routes and signal clearances (Issue #1469).
	 * Because kDisco runs on a single simulation thread, all the calls observe the same simulation
	 * state — no events interleave between them during a normal tick. The result is published via
	 * [latestCaptured] so off-thread [snapshot] callers see a consistent picture.
	 *
	 * [SimulationSnapshot.simTime] is set from [currentSimulationTime]; if called outside an
	 * active kDisco simulation (e.g. in unit tests), `simTime` falls back to `0.0`.
	 */
	override fun captureSnapshot(): SimulationSnapshot {
		val captured =
			SimulationSnapshot(
				simTime = currentSimulationTime(),
				semaphores = allSignalAspects(),
				blocks = allBlockOccupancies(),
				trainPositions = allTrainPositions(),
				timetables = allTrainTimetables(),
				trainPerceptions = allTrainPerceptions(),
				switches = allSwitchReadings(),
				contentions = allContentions(),
				routes = allRoutes(),
				signalClearances = allSignalClearances()
			)
		latestCaptured = captured
		return captured
	}

	// ── Grid scan ─────────────────────────────────────────────────────────

	/**
	 * Scans the grid once at construction time to build the semaphore list.
	 * Matches the strategy used by the animation controller.
	 */
	private fun buildSemaphoreCache(): List<DynamicRailSemaphore> = env.getRailWayNetGrid().cellsOfType()
}
