/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext.ReportType
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathResult
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetDiscovery
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery
import cz.vutbr.fit.interlockSim.context.navigation.TrainNavigationService
import cz.vutbr.fit.interlockSim.exceptions.requireSimulation
import cz.vutbr.fit.interlockSim.exceptions.requireSimulationNotNull
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.core.TrackOccupant
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.toDispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.util.Util
import cz.vutbr.fit.interlockSim.util.cellsOfType
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import cz.vutbr.fit.interlockSim.util.currentTimeMillisKMP
import cz.vutbr.fit.interlockSim.util.platformSleep
import io.github.oshai.kotlinlogging.KotlinLogging
import org.koin.core.component.KoinComponent

/**
 * Example of how the model works: controls six semaphores and 2 InOuts using dynamically
 * discovered paths.
 *
 * ## SP0.11 thin-shell refactor (Issue #733 — Goal 10)
 *
 * [ShuntingLoop] is now a thin kDisco process shell. It owns simulation lifecycle,
 * publishes observation snapshots for the off-kernel dispatcher driver, and drains
 * decisions posted back onto the sim thread via [controlStepListener]. Admission and
 * route-reservation policy live outside this class in the dispatcher-agent stack.
 *
 * Both train admission and forward-path advancement happen pre-hold in the same
 * iteration tick: [iteration] publishes one combined observation, then
 * [controlStepListener] applies the dispatcher's decisions before the per-iteration
 * `hold()` (SP0.11 — Issue #733). A newly admitted train therefore receives its
 * first path reservation in the same tick it is admitted.
 *
 * **SP0.11 responsibilities kept here:**
 * - simulation lifecycle (`hold`, `terminate`, `activate`)
 * - live block/input observation publishing for the external driver
 * - queued-train approval callback entry point
 * - test-observability counters tied directly to simulation state
 *
 * **Previous changes (Issue #280/#284):**
 * - Migrated from static cells to dynamic wrappers (DynamicInOut, DynamicRailSemaphore, DynamicRailSwitch)
 *
 * **Architecture:**
 * - Derives its layout and capacity from [Station]; the candidates the dispatcher chooses from come
 *   through [ReservationTargetQuery]
 * - Koin DI integration for service injection
 * - Optional [ControlStepListener] seam for sim-thread command draining
 *
 * @see ControlStepListener
 * @see docs/PATH_RESERVATION_ARCHITECTURE.md
 *
 * The loop keeps every sim-thread operation on itself as one facade (the capacity gate, its Start side
 * [recordCapacityRefusedEntry] and the admission End stay pairs on the same object); the facade exceeds
 * detekt's function limit, the way [cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry]
 * documents its own. `@Suppress("TooManyFunctions")` here, deliberately and only for that.
 */
@Suppress("TooManyFunctions")
class ShuntingLoop(
	context: SimulationContext,
	private val endTime: Long,
	/**
	 * Whether [startAction] activates [RealTimeSynch], pacing simulated time to the wall clock (GUI
	 * examples pass `true`; headless runs keep the default `false`). Read-only, so a caller can
	 * verify an example's real-time wiring (Issue #1277).
	 */
	val enableRealTimeSync: Boolean = false,
	initialSpeedMultiplier: Double = 1.0,
	/**
	 * Per-scenario override of the station capacity — the maximum number of trains that may be
	 * simultaneously approved (admitted) at any tick. `null` (the default) takes the capacity from
	 * the topology, [Station.topologyCapacity]: 2 for `vyhybna.xml` (tracks k1, k2), which equals
	 * [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS], so vyhybna behaves as before; another
	 * station gets its own track count, never the vyhybna default (Issue #1162).
	 *
	 * The resolved value ([stationCapacity]) is the hard capacity gate enforced by
	 * [approveQueuedTrain]: once [approwedTrains] is at capacity, further admissions for this
	 * tick are refused (a logged no-op) and the trains stay queued until a slot frees. By
	 * default the cap is the topology capacity, the physical track count: a train admitted
	 * beyond it would have no track left to occupy. A scenario override may exceed the
	 * topology capacity (warned at init) — the scenario that sets it owns that risk.
	 *
	 * @since SP2b.9 review follow-up (PR #811) — closes the "approve_train cap is not a hard
	 *   gate" finding. Previously [approveQueuedTrain] admitted blindly and the LLM path could
	 *   overshoot the capacity contract within a single cycle because the tool and the admission
	 *   safety net read stale approved-count snapshots; the sim-thread [approveQueuedTrain] is
	 *   the single chokepoint that owns the true count, so the gate lives here. Topology-derived
	 *   default since Goal 1B SP2.2 (Issue #1162).
	 */
	maxConcurrentTrains: Int? = null,
	/** Seed of the train generator's random stream; 0 is the historical value (Issue #1163). */
	seed: Long = 0L,
	/** Generate only this many trains; `null` generates until the end of the run (Issue #1163). */
	maxTrains: Int? = null,
	/**
	 * Whether the train generator draws only endpoint pairs with a switch-legal route
	 * ([SwitchLegalPairs], Issue #1376). The Praha arms set it: some of their cross-side pairs have a
	 * topological path but no switch-legal route, so such a train could never reach its destination.
	 * `false` (the default) keeps every opposite-side pair, as before; read-only, so a caller can
	 * verify an example's wiring.
	 */
	val switchLegalPairsOnly: Boolean = false,
	/**
	 * The planned entries this loop runs instead of its random train generator (Issue #1590): each
	 * planned train is queued at its entry InOut at its entry second, bound for its planned exit.
	 * `null` (the default) keeps the random generator, so every existing scenario runs as before. The
	 * random generator's settings ([seed], [maxTrains], [switchLegalPairsOnly]) do not apply to a
	 * plan, and giving one of them with a plan is rejected; the plan carries its own disturbance.
	 */
	private val plannedArrivals: PlannedArrivals? = null,
	/**
	 * Issue #1977: how many trains of the random generator may wait for approval at one entry. While any entry has
	 * this many, the generator draws no train, for no entry, and looks again every second. The default limits only a
	 * run with no end time ([NO_END_TIME]); `null` is no limit. Planned arrivals are never held back. The count
	 * groups the queued trains by their entry's name ([Train.timetableOriginName]); every shipped network names its
	 * InOuts uniquely, so a group is exactly one entry's queue. A run whose defaulting sees an endTime of
	 * [NO_END_TIME], explicit or not, gets the limit; an explicit [maxQueuedTrainsPerEntry] always decides.
	 */
	val maxQueuedTrainsPerEntry: Int? = if (endTime == NO_END_TIME) ENDLESS_RUN_QUEUE_LIMIT else null
) : Interlocking(context),
	SpeedControllable,
	KoinComponent,
	ApprovesTrains,
	ProvidesDispatchLoopObservation {
	@kotlin.concurrent.Volatile
	override var speedMultiplier: Double = initialSpeedMultiplier
		set(value) {
			require(value > 0.0) { "Speed multiplier must be positive, got: $value" }
			field = value
		}

	init {
		require(initialSpeedMultiplier > 0.0) {
			"Speed multiplier must be positive, got: $initialSpeedMultiplier"
		}
		require(maxQueuedTrainsPerEntry == null || maxQueuedTrainsPerEntry > 0) {
			"maxQueuedTrainsPerEntry must be positive, got: $maxQueuedTrainsPerEntry"
		}
		require(maxConcurrentTrains == null || maxConcurrentTrains > 0) {
			"maxConcurrentTrains must be positive, got: $maxConcurrentTrains"
		}
		require(plannedArrivals == null || (seed == 0L && maxTrains == null && !switchLegalPairsOnly)) {
			"Planned arrivals replace the random train generator: seed, maxTrains and switchLegalPairsOnly " +
				"do not apply (got seed $seed, maxTrains $maxTrains, switchLegalPairsOnly $switchLegalPairsOnly)"
		}
	}

	/** Whether this loop runs planned entries instead of its random train generator (Issue #1590). */
	val usesPlannedArrivals: Boolean get() = plannedArrivals != null

	// Inject registry for idempotent path reservation checks
	private val registry: PathReservationRegistry by lazy {
		context.scope.get<PathReservationRegistry>()
	}

	private val trainNavigationService: TrainNavigationService by lazy {
		context.getRoutingServices().getTrainNavigationService()
	}

	// The candidates the dispatcher chooses from; the read-only capability is served by the
	// same instance as the reserving service (Issue #970). The shell deliberately holds no
	// PathReservationService handle: selecting and applying a target is not its job
	// (Issue #1152 — see TargetSelectionSingleEntryTest).
	private val reservationTargetQuery: ReservationTargetQuery by lazy {
		context.getRoutingServices().getReservationTargetQuery()
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The end time of a run that has none: the loop only compares it with the simulation time. */
		const val NO_END_TIME: Long = Long.MAX_VALUE

		/** The queue limit per entry of a run with no end time (Issue #1977). */
		const val ENDLESS_RUN_QUEUE_LIMIT: Int = 3

		/** Distance to the signal ahead (m) at or under which a train counts as standing at it. */
		private const val STANDING_AT_SEPARATOR_TOLERANCE = 1e-6

		/** Report types enabled by the shunting-loop simulation scenario. */
		internal val ENABLED_REPORT_TYPES =
			arrayOf(
				ReportType.TRAIN_APPROVED,
				ReportType.TRAIN_EVENTS,
				ReportType.TRAIN_CONTINUOUS,
				ReportType.NODE_EVENTS
			)

		/**
		 * What keeps [station] from carrying a ShuntingLoop run; empty when it can. ShuntingLoop is
		 * the vyhybna scenario, generalised only as far as it really runs (Issue #1162):
		 * - at least one platform track;
		 * - InOuts of both orientations — its train generator pairs an InOut with one of the other
		 *   side, so Červený Újezd (two InOuts per side) runs and trains never go between same-side
		 *   exits (Issue #1163);
		 * - every entry/exit block ends at a home signal — the dispatcher only moves trains from
		 *   outer blocks toward a home signal. The signal direction is [Station]'s rule: a semaphore
		 *   there that governs travel towards the InOut (a departure signal) is named as the reason
		 *   (Issue #1272, wording #1298). An entry/exit block has at most one end semaphore cell -- its
		 *   other end is the InOut cell -- so at most one semaphore is ever named;
		 * - every RailSemaphore is a home signal or a platform-track end — the dispatcher only
		 *   reads block inputs at those signals, a train held at any other one would never move.
		 *
		 * The constructor enforces it and `:fast-sim` validates a network file with it before
		 * construction, so both read the one rule (it replaced the vyhybna coordinate contract).
		 */
		fun compatibilityIssues(station: Station): List<String> =
			buildList {
				if (station.platformTracks.isEmpty()) {
					add("no platform track: no block has a RailSemaphore at both ends facing away from it")
				}
				val orientations = station.inOuts.map { it.getOrientation() }.toSet()
				if (orientations.size < 2) {
					add(
						"ShuntingLoop needs InOuts on both sides (one of each orientation: its train generator " +
							"pairs opposite sides), found ${station.inOuts.size} InOut(s) on one side"
					)
				}
				station.entryExitBlocks.filter { it.signals.isEmpty() }.forEach { entryExit ->
					val reason =
						entryExit.misdirectedSignals.firstOrNull()?.let { signal ->
							"its end RailSemaphore ${signal.name.ifBlank { Station.UNNAMED }} governs travel " +
								"towards the InOut (a departure signal), so no home signal (vjezdové návěstidlo) " +
								"protects the incoming train"
						} ?: "it does not end at a RailSemaphore"
					add("entry/exit block ${entryExit.name} ${entryExit.id} has no home signal: $reason")
				}
				val attached = station.allBlocks.flatMap { it.signals }.toSet()
				val unattached = station.signals.count { it !in attached }
				if (unattached > 0) {
					add("$unattached RailSemaphore(s) are neither a home signal nor a platform-track end")
				}
			}
	}

	// Queue of not-yet-approved trains - otherwise the list the dispatcher picks from
	private val unapprowedTrains: ArrayDeque<Train> = ArrayDeque()

	/**
	 * Trains admitted for dispatch, held as an immutable copy-on-write list (Issue #994).
	 *
	 * **Threading contract:** written only on the kDisco simulation thread, one whole-list
	 * replacement at a time; read from any thread. `@Volatile` publishes each replacement, so a
	 * reader always walks a frozen list and can never observe a half-applied mutation. That is what
	 * makes [getApprovedTrains] safe for the off-kernel dispatcher driver thread this class starts
	 * in [startAction] — before the copy-on-write conversion the getter copied the live mutable
	 * list, so a concurrent admission or retirement could tear the copy (a `null` element, an
	 * `IndexOutOfBoundsException` from the single-element fast path, or a
	 * `ConcurrentModificationException`).
	 *
	 * A lock was deliberately not used: the sibling reader [MultiTrainLoop.getTrainSnapshot] can be
	 * re-entered on the simulation thread from inside the collision-warning emit path, and the
	 * non-reentrant `kotlinx.atomicfu.locks.SynchronizedObject` available in `commonMain` (see
	 * [DispatcherModeState]) would deadlock there; both loops therefore use the same pattern.
	 * `Collections.synchronizedList` and `CopyOnWriteArrayList` are JVM-only and are rejected by
	 * the `commonMain` purity gate.
	 */
	@kotlin.concurrent.Volatile
	private var approwedTrains: List<Train> = emptyList()
	private val generator: Generator =
		plannedArrivals?.let { PlannedGenerator(context, it) } ?: InnerGenerator(context, seed, maxTrains)

	/** The train generator of this loop, for tests. */
	internal val trainGenerator: Generator get() = generator

	/** Whether the random generator waits for a full entry queue (Issue #1977), for tests. */
	internal val isTrainGeneratorPaused: Boolean get() = (generator as? InnerGenerator)?.paused == true

	/** The planned trains queued so far, in queue order (Issue #1590); written on the simulation thread. */
	private val plannedEntryLog: MutableList<EnteredPlannedTrain> = mutableListOf()

	/**
	 * The timetable number of each planned train by its run-local name (Issue #1644), republished whole on the
	 * simulation thread when the train is queued, before any snapshot names it; read from any thread.
	 */
	@kotlin.concurrent.Volatile
	private var plannedTrainNumbers: Map<String, Int> = emptyMap()

	/**
	 * Issue #1627: the queued trains whose `approve_train` the capacity gate of [approveQueuedTrain] refused and that
	 * are not approved yet: each one's refused-entry wait is open. Only a record; nothing re-issues the approval.
	 */
	private val capacityRefusedTrains: MutableSet<String> = mutableSetOf()
	private val innerTrackBlocks: MutableList<DynamicTrackBlock> = mutableListOf()

	/** The station tracks by block, for the planned stops of planned trains (Issue #1590); filled in `init`. */
	private val stationTracks: MutableMap<TrackSection, StationTrack> = mutableMapOf()

	/** The signal names of each station track by its `Station` name, for the planned-track pick (Issue #1590). */
	private val stationTrackSignalNames: MutableMap<String, Set<String>> = mutableMapOf()

	/**
	 * The usable length of the station track each of its two signals bounds (Issue #1640), by signal name; filled in
	 * `init` from `Station.StationBlock.usableLengthMetres`, topology only.
	 */
	private val stationTrackLengthBySignal: MutableMap<String, Double> = mutableMapOf()

	/**
	 * The admission cap this loop enforces: the scenario override, else the station's topology
	 * capacity (Issue #1162). Not to be confused with [getMaxConcurrentTrains], the observed peak.
	 */
	val stationCapacity: Int

	/**
	 * The station's capacity from its topology alone ([Station.topologyCapacity]), whatever the
	 * scenario override; recorded next to the cap the dispatcher is shown (Issue #1304, #1276).
	 *
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	val topologyCapacity: Int
	private val outerTrackblocks: MutableMap<DynamicTrackBlock, DynamicRailSemaphore> = mutableMapOf()

	/**
	 * Optional listener called at the start of each [iteration] to drain and apply
	 * any pending decisions from the cross-thread command queue (SP0.9 — Issue #731).
	 *
	 * Set this **before** `context.run()` is called; the field is read on the kDisco
	 * sim thread only, so no additional synchronization is needed after startup wiring
	 * is complete.  Typical value:
	 * [DispatchDecisionApplier][cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier]
	 * from `:dispatcher-agent`.
	 *
	 * @since Issue #731 (SP0.9 — Goal 10)
	 */
	var controlStepListener: ControlStepListener? = null

	/**
	 * SP0.11: Hook called every [iteration] to publish a fresh
	 * [SimulationSnapshot][cz.vutbr.fit.interlockSim.ports.SimulationSnapshot] for the off-kernel
	 * driver thread. Set this to
	 * [captureSnapshot][cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort.captureSnapshot] of the
	 * externally-created perception port (wired in ExampleRegistry or Frame) before
	 * `context.run()`.
	 *
	 * The returned snapshot is published together with the tick's queue and block inputs as
	 * one tick-stamped [TickObservation] (Issue #1354), so a reader gets all of them from the
	 * same tick in one read. Without a hook the record carries
	 * [SimulationSnapshot.EMPTY][cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.EMPTY].
	 *
	 * @since Issue #733 (SP0.11 — Goal 10); returns the snapshot since Issue #1354
	 */
	var snapshotCaptureHook: (() -> SimulationSnapshot)? = null

	/**
	 * `true` from [startAction] to the moment [interLoopSleep] detects the end condition,
	 * or until [signalStopped] is called from the GUI manual-stop path (Issue #1032).
	 */
	@kotlin.concurrent.Volatile
	private var simActive: Boolean = false

	// SP0.11: Observation data published at the start of each iteration for the off-kernel
	// driver thread. Written on the single kDisco sim thread as a single immutable snapshot
	// so the driver thread always observes a consistent set of fields from the SAME sim tick
	// (three independent @Volatile fields could be read cross-tick, producing a stale
	// pathAlreadyExtendedBeyond and a duplicate re-decide). @Volatile ensures visibility.
	@kotlin.concurrent.Volatile
	private var latestObservation: TickObservation =
		TickObservation(queuedTrains = emptyList(), innerBlockInputs = emptyList(), outerBlockInputs = emptyList())

	// Issue #1354: tick stamp of the next published [TickObservation] — an iteration counter,
	// not simulation time. Sim-thread only; 0 in a record means nothing has been published.
	private var publishedTickCount: Long = 0L

	/**
	 * Immutable per-tick observation bundle published for the off-kernel driver thread.
	 * The three lists and the perception [snapshot] are computed together on the sim thread
	 * and published via a single [latestObservation] reference write, so a reader either sees
	 * all of them from tick N or all of them from tick N-1 — never a mix (Issue #1354).
	 *
	 * Public so off-kernel callers (e.g. [cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver])
	 * can read the whole record — the three lists plus the tick stamp and perception snapshot —
	 * with a single [getLatestObservation] call instead of separate accessor calls, which would
	 * defeat the single-tick atomicity this type exists to guarantee.
	 *
	 * @property tick Iteration counter of the publishing tick, starting at 1 and rising by one
	 *   per control step; 0 means nothing has been published. Not simulation time.
	 * @property snapshot The perception snapshot [snapshotCaptureHook] returned in the same
	 *   tick; [SimulationSnapshot.EMPTY] before the first publish or without a hook.
	 * @property plannedStopPendingTrains The queued and approved trains whose `awaitsPlannedDeparture` holds this
	 *   tick, sorted (#1678 chain ruling, 2026-12-15); read-only bookkeeping, no decision of this loop reads it.
	 *
	 * @since Issue #733 (SP0.11 — Goal 10); single-snapshot publication added by the
	 *   SP0.11 review follow-up; made public by the tearing-fix follow-up; [tick] and
	 *   [snapshot] added by Issue #1354
	 */
	data class TickObservation(
		val queuedTrains: List<QueuedTrainObservation>,
		val innerBlockInputs: List<BlockInputObservation>,
		val outerBlockInputs: List<BlockInputObservation>,
		val tick: Long = 0L,
		val snapshot: SimulationSnapshot = SimulationSnapshot.EMPTY,
		val plannedStopPendingTrains: List<String> = emptyList()
	)

	// Test-observability counters (#365) — incremented from existing lifecycle sites only.
	// Not atomic: ShuntingLoop runs on the single kDisco dispatcher thread, so all increment
	// sites (placeTrain, iteration, incrementBlockTransition, incrementFailedReservation)
	// serialize naturally. If a future dispatcher becomes concurrent, these need atomicfu.
	private var trainsEnteredCount: Int = 0
	private var trainsExitedCount: Int = 0
	private var maxConcurrentTrainsCount: Int = 0
	private var failedReservationsCount: Int = 0
	private val blockTransitionsByTrain: MutableMap<String, Int> = mutableMapOf()

	/**
	 * Issue #1299: when each train started waiting for its own exit at a block input — the
	 * simulation time of the first tick at which [ReservationTargetPolicy.isWaitingForOwnExit] held
	 * there, keyed by train and input. It lives in the shell, not in a dispatcher, so every
	 * dispatcher arm reads the same wait from [BlockInputObservation.destinationWaitSeconds].
	 * Rebuilt on every tick from the inputs that are still waiting ([ownExitWaitsThisTick]), so a
	 * wait ends as soon as the exit becomes available, the train moves on or leaves.
	 */
	private var ownExitWaitingSince: Map<String, Double> = emptyMap()
	private val ownExitWaitsThisTick: MutableMap<String, Double> = mutableMapOf()

	/**
	 * Issue #1387: the trains whose timetable exit has been listed as a station-exit candidate in at
	 * least one of their observations. A train leaving by another exit is class B when it is in this
	 * set and class A when it is not; the entry is dropped when the train is pruned.
	 */
	private val ownExitOfferedTrains: MutableSet<String> = mutableSetOf()
	private var wrongOutClassACount: Int = 0
	private var wrongOutClassAFallbackCount: Int = 0

	/**
	 * Issue #1387: the class-A fallback record [classifyWrongOut] reads; the record's rules and its
	 * bounded lifetime are [WrongOutFallbackRecorder]'s.
	 */
	private val wrongOutFallbackRecorder = WrongOutFallbackRecorder()
	private var wrongOutClassBCount: Int = 0

	/**
	 * Issue #1387: the exits reachable beyond each signal ([exitsReachableBeyond]), per loop instance.
	 * The interlocking's next-target lists are topology only, so one walk per signal and run suffices.
	 */
	private val exitsReachableBeyondMemo: MutableMap<DynamicRailSemaphore, Set<String>> = mutableMapOf()

	/**
	 * Issue #1387: the network's signals by name, to resolve a [CandidateTarget] back to its signal.
	 * Name-keyed because [CandidateTarget.name] is the only fact the observation carries. Collision
	 * safe today: the shipped networks' signals are named in data, and an unnamed one gets the unique
	 * auto-name `S_<x>_<y>` ([cz.vutbr.fit.interlockSim.xml.GeneratedSemaphoreName]).
	 */
	private val semaphoresByName: Map<String, DynamicRailSemaphore> by lazy {
		env.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>().associateBy { it.name }
	}

	private inner class RealTimeSynch : LoopProcess() {
		private var beginTime: Long = 0

		override suspend fun startAction() {
			interLoopSleep()
		}

		override suspend fun iteration() {
			val iterationEndTime: Long = currentTimeMillisKMP()
			val targetInterval = (1000.0 / speedMultiplier).toLong()
			val sleepTime: Long = targetInterval - (iterationEndTime - beginTime)
			if (sleepTime > 10) {
				// platformSleep restores the interrupt flag on InterruptedException (JVM only).
				// Simulation termination is handled by LoopProcess.terminate() setting the flag
				// which is checked between iterations — platformSleep interrupt does not cause a tight loop.
				platformSleep(sleepTime)
			}
		}

		override suspend fun interLoopSleep() {
			beginTime = currentTimeMillisKMP()
			hold(1.0)
		}
	}

	private inner class InnerGenerator(
		context: SimulationEnvironment,
		seed: Long,
		maxTrains: Int?
	) : Generator(context, seed = seed, maxTrains = maxTrains) {
		// Created only when the restriction is on, so a loop without it never touches SwitchLegalPairs.
		private val legalPairs by lazy { SwitchLegalPairs(context) }

		override fun isPairAcceptable(
			from: DynamicInOut,
			to: DynamicInOut
		): Boolean = !switchLegalPairsOnly || legalPairs.accepts(from, to)

		override fun placeTrain(train: Train) {
			queueGeneratedTrain(train)
		}

		/**
		 * Issue #1977: whether the generator waits because an entry queue is full. Simulation thread only, like every
		 * state of this process.
		 */
		var paused = false
			private set

		override suspend fun iteration() {
			val wasPaused = paused
			paused = isAnEntryQueueFull()
			if (!paused) {
				super.iteration()
			} else if (!wasPaused) {
				logger.info {
					"Train generator paused: $maxQueuedTrainsPerEntry trains wait at one entry (t=${time()})"
				}
			}
		}

		override suspend fun interLoopSleep() {
			// A pause draws no random number, so the trains after it are drawn in the same order.
			if (paused) hold(1.0) else super.interLoopSleep()
		}

		private fun isAnEntryQueueFull(): Boolean {
			val limit = maxQueuedTrainsPerEntry ?: return false
			return unapprowedTrains
				.groupingBy { it.timetableOriginName }
				.eachCount()
				.values
				.any { it >= limit }
		}
	}

	/**
	 * Queues [PlannedArrivals] entries at their entry second (Issue #1590). The plan is drawn once in
	 * [startAction], on the simulation thread; the generator then holds until the next entry second
	 * and queues every train due by then, so a train enters exactly at its second.
	 */
	private inner class PlannedGenerator(
		context: SimulationEnvironment,
		private val arrivals: PlannedArrivals
	) : Generator(context, shuffleInOuts = false) {
		private val pending: ArrayDeque<PlannedEntry> = ArrayDeque()

		/** The loop's InOuts by name (Issue #1590), as [semaphoresByName] does for the semaphore grid. */
		private val inOutsByName: Map<String, DynamicInOut> by lazy { env.getInOuts().associateBy { it.name } }

		override suspend fun startAction() {
			super.startAction()
			val drawn = arrivals.draw()
			validateDrawn(drawn)
			pending.addAll(drawn.sortedWith(PlannedEntry.ENTRY_ORDER))
			holdUntilNextEntry()
		}

		/**
		 * Rejects a plan the loop cannot run, before anything is queued (Issue #1590). [PlannedEntry]
		 * already makes a run-invariant entry unrepresentable: its seconds are finite and its entry
		 * second is not negative, enforced at construction. The list-level rules stay here: a repeated
		 * train number would break the train's identity across runs ([PlannedEntry.number]), and the
		 * entry and exit names must be InOuts of this network, or the plan would fail mid-run, at the
		 * train's entry second, instead of here at t=0.
		 */
		private fun validateDrawn(drawn: List<PlannedEntry>) {
			val duplicateNumbers = drawn.groupBy { it.number }.filterValues { it.size > 1 }.keys
			require(duplicateNumbers.isEmpty()) {
				"Planned train numbers must be unique, found these more than once: ${duplicateNumbers.joinToString(", ")}"
			}
			drawn.forEach { entry ->
				listOf(entry.entry, entry.exit).forEach { name ->
					require(name in inOutsByName) { "Planned train ${entry.number}: no InOut named $name" }
				}
			}
		}

		override suspend fun iteration() {
			while (pending.isNotEmpty() && pending.first().entrySecond <= time()) {
				enter(pending.removeFirst())
			}
		}

		override suspend fun interLoopSleep() {
			if (pending.isEmpty()) {
				passivate() // wakes only through terminate()
				return
			}
			holdUntilNextEntry()
		}

		private suspend fun holdUntilNextEntry() {
			val wait = (pending.firstOrNull() ?: return).entrySecond - time()
			if (wait > 0.0) hold(wait)
		}

		override fun placeTrain(train: Train) {
			queueGeneratedTrain(train)
		}

		private fun enter(entry: PlannedEntry) {
			val from = inOutsByName[entry.entry] ?: error("Planned train ${entry.number}: no InOut named ${entry.entry}")
			val to = inOutsByName[entry.exit] ?: error("Planned train ${entry.number}: no InOut named ${entry.exit}")
			val departure = maxOf(entry.plannedDepartureSecond, entry.entrySecond)
			val train = Train(env, Timetable(from, to, Time(entry.entrySecond), Time(departure), entry.length))
			entry.plannedTrack?.let { planned ->
				requireSimulation(planned in stationTrackSignalNames) {
					"Planned train ${entry.number}: no station track named $planned"
				}
				train.plannedStop =
					PlannedStop(entry.number, planned, entry.minimumDwellSeconds, entry.plannedDepartureSecond, stationTracks)
			}
			// The name -> number map is published before the entry, so a reader that pairs getPlannedEntryLog()
			// with plannedTrainNumberOf is never halfway behind: the map never misses a queued train.
			plannedTrainNumbers = plannedTrainNumbers + (train.name to entry.number)
			plannedEntryLog +=
				EnteredPlannedTrain(entry.number, train.name, train.timetableOriginName, train.timetableDestinationName, time())
			placeTrain(train)
			trains.add(train)
		}
	}

	/** Queues a generated [train] at its entry InOut; both generators end here. */
	private fun queueGeneratedTrain(train: Train) {
		// Issue #1580: the train reads this loop's hold table for the hold-aware stall horizon.
		train.holdEvaluatorSource = { holdEvaluator }
		// Issues #1675, #1976: the train asks this loop's stall deferral whether its wait is normal; null unless armed.
		train.stallDeferralSource = { stallDeferral }
		unapprowedTrains.addLast(train)
		trainsEnteredCount++
		blockTransitionsByTrain[train.name] = 0
		// Goal 6 SP2 (Issue #673): the train waits at its entry InOut from here; record only.
		emitTrainJourneyEvent(
			TrainJourneyEvent.Queued(train.name, train.timetableOriginName, train.timetableDestinationName, time())
		)
	}

	init {
		requireSimulation(context.getGraph().size() > 0) {
			"Railway network graph is empty - load a network XML first"
		}

		// Goal 1B SP2.1 (Issue #1161, SIM-004): the blocks and signals come from the topology
		// through [Station] instead of hand-written coordinates. On vyhybna.xml the derivation
		// yields exactly the former lookup (pinned by StationTest):
		// - innerTrackBlocks: platform tracks with RailSemaphore ends only (k1, k2)
		// - outerTrackblocks: entry/exit blocks with one InOut end, to their home signal (kB, kA)
		val station = Station.from(context)
		val issues = compatibilityIssues(station)
		requireSimulation(issues.isEmpty()) {
			"ShuntingLoop only works with vyhybna.xml-like stations: ${issues.joinToString("; ")}"
		}
		station.applyBlockNames()
		stationCapacity = station.capacity(scenarioOverride = maxConcurrentTrains)
		topologyCapacity = station.topologyCapacity
		// SP2.2 review tripwire (Issue #1162): the override wins by design, but a value above
		// the station's real track count is worth a warn line — it changes no verdict.
		if (maxConcurrentTrains != null && maxConcurrentTrains > station.topologyCapacity) {
			logger.warn {
				"ShuntingLoop: scenario override $maxConcurrentTrains exceeds the topology " +
					"capacity ${station.topologyCapacity}; the override wins"
			}
		}
		logger.info {
			"ShuntingLoop: station capacity $stationCapacity " +
				"(topology ${station.topologyCapacity}, scenario override ${maxConcurrentTrains ?: "none"})"
		}
		val signalledEntryExitBlocks = station.entryExitBlocks.filter { it.signals.isNotEmpty() }

		innerTrackBlocks.addAll(station.platformTracks.map { it.block })
		for (track in station.platformTracks) {
			stationTracks[track.block] = StationTrack(track.name, track.signals)
			stationTrackSignalNames[track.name] = track.signals.map { it.name }.toSet()
			track.signals.forEach { stationTrackLengthBySignal[it.name] = track.usableLengthMetres }
		}
		for (entryExit in signalledEntryExitBlocks) {
			// single() stays a loud failure: direction-aware signals (Issue #1192) may add a
			// second entry/exit signal, and then this must be decided, not silently picked.
			outerTrackblocks[entryExit.block] = entryExit.signals.single()
		}
	}

	override suspend fun startAction() {
		simActive = true
		env.addReportTypes(*ENABLED_REPORT_TYPES)

		// Conditionally activate real-time synchronization for GUI mode
		if (enableRealTimeSync) {
			activate(RealTimeSynch())
		}

		Process.activate(generator)
		// Issue #1585: no dispatcher thread starts here. The host starts the dispatcher runtime of
		// :dispatcher-agent before `context.run()` and stops it after; this loop only publishes the observation
		// and runs the control-step listener.
	}

	override suspend fun iteration() {
		// Prune terminated trains first so the snapshot reflects accurate approved-train counts.
		// Copy-on-write: publish the survivors as one new list instead of removing in place,
		// so an off-thread reader never walks a list that is being mutated (Issue #994).
		if (approwedTrains.any { it.terminated() }) {
			val (terminated, survivors) = approwedTrains.partition { it.terminated() }
			approwedTrains = survivors
			trainsExitedCount += terminated.size
			terminated.forEach(::classifyWrongOut)
		}
		env.getRoutingServices().getReservationExpiry().expireStaleReservations() // Issue #1174
		// Issue #1483 (ADR part 2 §2.5): end the holds that are due, before the publication, so the snapshot shows
		// the released state. A no-op with an empty hold table.
		val activeBeforeHolds = simActive
		holdEvaluator?.evaluateHolds()
		// Issue #1580 review: the hold clock may have ended the run in the evaluation just made. The kDisco stop is
		// only a request, so this iteration would go on into the control step, which a console barrier blocks for a
		// permit that the stopped driver never releases. Only a stop made by THIS evaluation counts: after the natural
		// end `simActive` is false when the iteration starts, and that last iteration's closing hold is what lets the
		// kernel take the stop. The hold is kept here for the same reason.
		if (activeBeforeHolds && !simActive) {
			hold(1.0)
			return
		}

		// SP0.11: Publish a fresh snapshot and per-block observation data for the off-kernel
		// driver thread.  Published before the applier fires so the applier's callbacks and
		// the driver read current-tick state.  Written on the single kDisco sim thread as a
		// single immutable [TickObservation] reference write; @Volatile ensures visibility.
		// Issue #1354: the snapshot rides in the same record, stamped with this tick's number.
		val captured = snapshotCaptureHook?.invoke() ?: SimulationSnapshot.EMPTY
		latestObservation =
			TickObservation(
				queuedTrains =
					unapprowedTrains.map {
						QueuedTrainObservation(it.name, it.timetableDestinationName, it.timetableOriginName)
					},
				innerBlockInputs =
					innerTrackBlocks.flatMap { block ->
						block.ends().map { end -> toBlockInputObservation(block, Util.assertInstanceOf<DynamicRailSemaphore>(end)) }
					},
				outerBlockInputs = outerTrackblocks.map { (block, sem) -> toBlockInputObservation(block, sem) },
				tick = ++publishedTickCount,
				snapshot = captured,
				// #1678 chain ruling: read-only bookkeeping for the V2 translator; sorted, never in hash-set order.
				plannedStopPendingTrains =
					(approwedTrains + unapprowedTrains).filter { it.awaitsPlannedDeparture }.map { it.name }.sorted()
			)
		ownExitWaitingSince = ownExitWaitsThisTick.toMap()
		ownExitWaitsThisTick.clear()

		// SP0.9: Drain and apply any decisions posted to the cross-thread command queue.
		controlStepListener?.onControlStep()

		if (approwedTrains.size > maxConcurrentTrainsCount) {
			maxConcurrentTrainsCount = approwedTrains.size
		}
		// This hold is only HALF the control period. [LoopProcess.actions] runs `iteration()` and
		// then `interLoopSleep()`, which holds another 1.0 (see [interLoopSleep] below), so the
		// effective control tick — the interval between successive `iteration()` calls, and hence
		// between successive [controlStepListener] callbacks — is **2.0 simulated seconds**, not
		// 1.0. Simulated time still advances in 1.0 increments; it is the control step that fires
		// every 2.0. Pinned by `ShuntingLoopControlPeriodTest` (`:dispatcher-agent`): endTime = 20
		// yields 11 control steps, at t = 0, 2, 4, …, 20.
		hold(1.0)
	}

	/**
	 * Computes the [BlockInputObservation] for [block] toward [to] from live
	 * block/registry state — the directional facts [DispatchObservation]'s
	 * [SimulationSnapshot][cz.vutbr.fit.interlockSim.ports.SimulationSnapshot]
	 * cannot carry (see [BlockInputObservation] KDoc).
	 *
	 * [BlockInputObservation.candidateTargets] lists every next separator one section ahead of
	 * [to] with its availability ([ReservationTargetQuery.findReservationTargetCandidates]) — the
	 * read-only twin of the pre-#729 `reservePathToAnyNextSemaphore(to)` call; the
	 * [Dispatcher] chooses among them (Issue #970), and that list is the only target-selection
	 * input it gets (Issue #1152). [BlockInputObservation.destinationName] carries the owning
	 * train's timetable exit next to it (Issue #1278), and [BlockInputObservation.destinationWaitSeconds]
	 * how long the train has waited here for that exit while it is a candidate but not available
	 * (Issue #1299).
	 */
	private fun toBlockInputObservation(
		block: DynamicTrackBlock,
		to: DynamicRailSemaphore
	): BlockInputObservation {
		val state = block.getState()
		val ownerTrainId =
			when (state) {
				TrackFacility.State.FREE -> null
				TrackFacility.State.RESERVED -> block.trainName
				TrackFacility.State.OCCUPIED -> requireSimulationNotNull(block.getTrackOccupant()).name
			}
		val isApproachingThisInput =
			state == TrackFacility.State.OCCUPIED &&
				requireSimulationNotNull(block.getTrackOccupant()).nextSemaphore() == to
		val pathSetUpTowardThisInput =
			state == TrackFacility.State.RESERVED &&
				block.isSetUpPath(env.toDynamic(block.getSecondEnd(to)))
		val pathAlreadyExtendedBeyond = ownerTrainId != null && registry.isPathExtendedBeyond(ownerTrainId, to)
		val awaitingRouteExtension =
			pathAlreadyExtendedBeyond &&
				isApproachingThisInput &&
				isStandingAwaitingExtension(requireSimulationNotNull(block.getTrackOccupant()), to)
		// Issue #1244: resolved only in the awaiting state, so the per-tick hot path reads nothing new.
		val heldRouteEndName =
			if (awaitingRouteExtension) {
				registry.getPathInfo(requireSimulationNotNull(ownerTrainId))?.target?.routeEndpointName()
			} else {
				null
			}
		val candidateTargets =
			findForwardReservationCandidates(
				to,
				isApproachingThisInput,
				pathSetUpTowardThisInput,
				pathAlreadyExtendedBeyond,
				awaitingRouteExtension,
				ownerTrainId
			)
		val (destinationName, destinationReachableVia) =
			destinationReachableViaFor(ownerTrainId, candidateTargets, awaitingRouteExtension)
		// Issue #1590: the planned-track pick and the planned dwell, read only for a planned train.
		val plannedOwner =
			ownerTrainId?.let { owner -> approwedTrains.firstOrNull { it.name == owner } }?.takeIf { it.plannedStop != null }
		val plannedVia = plannedViaFor(plannedOwner, destinationReachableVia)
		val ownerAwaitsPlannedDeparture =
			plannedOwner != null && block in stationTracks && plannedOwner.awaitsPlannedDeparture
		val blockId = requireNotNull(block.name) { "ShuntingLoop-owned blocks are always named" }
		// Issue #1590 (Copilot review round): while the owner awaits its planned departure its own-exit wait is
		// not measured at all, so the clock — rebuilt every tick from the reads above — starts only at the
		// ready second. Otherwise a blocked own exit would age toward OWN_EXIT_WAIT_BOUND_SECONDS during the
		// dwell and the first ready tick would hand the departure to another exit instead of holding out.
		val destinationWaitSeconds =
			if (
				!ownerAwaitsPlannedDeparture &&
				ReservationTargetPolicy.isWaitingForOwnExit(candidateTargets, destinationName)
			) {
				ownExitWaitSeconds("$ownerTrainId@$blockId>${to.name}")
			} else {
				null
			}
		val observation =
			BlockInputObservation(
				blockId = blockId,
				towardSemaphoreName = to.name,
				candidateTargets = candidateTargets,
				state = state,
				ownerTrainId = ownerTrainId,
				isApproachingThisInput = isApproachingThisInput,
				pathSetUpTowardThisInput = pathSetUpTowardThisInput,
				pathAlreadyExtendedBeyond = pathAlreadyExtendedBeyond,
				awaitingRouteExtension = awaitingRouteExtension,
				heldRouteEndName = heldRouteEndName,
				destinationName = destinationName,
				destinationWaitSeconds = destinationWaitSeconds,
				destinationReachableVia = destinationReachableVia,
				plannedVia = plannedVia,
				ownerAwaitsPlannedDeparture = ownerAwaitsPlannedDeparture,
				ownerReadySecond = if (ownerAwaitsPlannedDeparture) plannedOwner.plannedReadySecond else null,
				tooShortVia = tooShortViaFor(ownerTrainId, candidateTargets)
			)
		// Issue #1387: the class-A fallback record's per-observation update ([WrongOutFallbackRecorder]).
		wrongOutFallbackRecorder.observe(observation)
		return observation
	}

	/**
	 * The #1278/#1387 tail of [toBlockInputObservation] (Sonar S3776): the owner's timetable exit,
	 * the signal candidates beyond which it is reachable, and the offered mark the #1387
	 * classification reads ([ownExitOfferedTrains]). Extracted verbatim from
	 * [toBlockInputObservation], same statements, so the event order is unchanged.
	 */
	private fun destinationReachableViaFor(
		ownerTrainId: String?,
		candidateTargets: List<CandidateTarget>,
		awaitingRouteExtension: Boolean
	): Pair<String?, Set<String>> {
		// Issue #1278: the owner's timetable exit, resolved only where candidates were searched for.
		val destinationName =
			if (candidateTargets.isEmpty()) {
				null
			} else {
				approwedTrains.firstOrNull { it.name == ownerTrainId }?.timetableDestinationName
			}
		val ownExitListed =
			destinationName != null &&
				candidateTargets.any { it.kind == SeparatorKind.IN_OUT && it.name == destinationName }
		if (ownExitListed) ownExitOfferedTrains.add(requireSimulationNotNull(ownerTrainId)) // Issue #1387
		// Issue #1387 (TSE ruling): the signal candidates beyond which the own exit is reachable, so the
		// pick prefers a platform track whose exit side offers it. Not while the own exit is itself a
		// candidate (#1278/#1299 decide) or while awaiting an extension (#1244 guard).
		val destinationReachableVia =
			if (destinationName == null || ownExitListed || awaitingRouteExtension) {
				emptySet()
			} else {
				candidateTargets
					.filter { it.kind == SeparatorKind.SEMAPHORE }
					.mapNotNull { candidate -> semaphoresByName[candidate.name] }
					.filter { destinationName in exitsReachableBeyond(it) }
					.map { it.name }
					.toSet()
			}
		return destinationName to destinationReachableVia
	}

	/**
	 * Issue #1640 (traffic-simulation-expert ruling, fork B): the signal candidates that lead onto a station track
	 * shorter than [ownerTrainId]'s train; empty without candidates, without a known owner, and whenever every track
	 * is long enough (every shipped network). Reads topology and the train length only.
	 */
	private fun tooShortViaFor(
		ownerTrainId: String?,
		candidateTargets: List<CandidateTarget>
	): Set<String> {
		if (candidateTargets.isEmpty()) return emptySet()
		val trainLength = approwedTrains.firstOrNull { it.name == ownerTrainId }?.trainLength ?: return emptySet()
		return candidateTargets
			.filter { candidate ->
				candidate.kind == SeparatorKind.SEMAPHORE &&
					stationTrackLengthBySignal[candidate.name]?.let { it < trainLength } == true
			}.mapTo(mutableSetOf()) { it.name }
	}

	/**
	 * Issue #1590 (traffic-simulation-expert ruling, decision 4): the signal candidates of [destinationReachableVia]
	 * (the switch-legal set) that are signals of [owner]'s planned station track; empty for a train without one.
	 */
	private fun plannedViaFor(
		owner: Train?,
		destinationReachableVia: Set<String>
	): Set<String> {
		val planned = owner?.plannedStop?.plannedTrack ?: return emptySet()
		if (destinationReachableVia.isEmpty()) return emptySet()
		return destinationReachableVia intersect stationTrackSignalNames[planned].orEmpty()
	}

	/**
	 * The simulation seconds the wait under [waitKey] has lasted (Issue #1299): `0.0` on the tick it
	 * starts, then the time since that tick. Marks the wait as still running this tick.
	 */
	private fun ownExitWaitSeconds(waitKey: String): Double {
		val now = time()
		val since = ownExitWaitingSince[waitKey] ?: now
		ownExitWaitsThisTick[waitKey] = since
		return now - since
	}

	/**
	 * The names of the station exits reachable beyond [signal] (Issue #1387): a walk over the
	 * interlocking's next-target lists ([ReservationTargetQuery.findReservationTargetCandidates],
	 * FREE-only, availability ignored), collecting every InOut and continuing through every signal.
	 * Topology only, so the answer is memoised per signal for the life of this loop.
	 */
	internal fun exitsReachableBeyond(signal: DynamicRailSemaphore): Set<String> =
		exitsReachableBeyondMemo.getOrPut(signal) {
			val exits = mutableSetOf<String>()
			val visited = mutableSetOf(signal)
			val queue = ArrayDeque(listOf(signal))
			while (queue.isNotEmpty()) {
				for (candidate in reservationTargetQuery.findReservationTargetCandidates(queue.removeFirst(), null)) {
					when (val separator = candidate.separator) {
						is DynamicInOut -> exits.add(separator.name)
						is DynamicRailSemaphore -> if (visited.add(separator)) queue.addLast(separator)
						else -> Unit
					}
				}
			}
			exits
		}

	/**
	 * Issue #1387: classifies a pruned [train] that left by another exit than its timetable's — class
	 * A when its own exit was never offered as a station-exit candidate, class B when it was — and
	 * logs one line for it. A class A line is tagged "fallback" when the train still carries a
	 * [WrongOutFallbackRecorder] record (the steer applied and was lost at its deciding pick), else
	 * "blind". Runs at prune time, like [getTrainsExited]'s count.
	 */
	private fun classifyWrongOut(train: Train) {
		val offered = ownExitOfferedTrains.remove(train.name)
		val busyPlatforms = wrongOutFallbackRecorder.remove(train.name)
		val exit = train.exitName ?: return
		if (exit == train.timetableDestinationName) return
		val verdict =
			when {
				offered -> {
					"class B (its own exit was offered but not taken)"
				}

				busyPlatforms != null -> {
					"class A (its own exit was never offered; fallback: platform(s) " +
						"${busyPlatforms.sorted().joinToString(", ")} toward its exit were busy)"
				}

				else -> {
					"class A (its own exit was never offered; blind: no platform toward its exit was available or reachable)"
				}
			}
		when {
			offered -> {
				wrongOutClassBCount++
			}

			busyPlatforms != null -> {
				wrongOutClassACount++
				wrongOutClassAFallbackCount++
			}

			else -> {
				wrongOutClassACount++
			}
		}
		logger.info {
			"${time()} WRONG_OUT: ${train.name} left by $exit instead of its timetable exit " +
				"${train.timetableDestinationName}: $verdict"
		}
	}

	/**
	 * Whether [occupant] stands at [to] held there by an ownership conflict although its stored
	 * route runs past [to] (Issue #1060): navigation cannot build a leg out of the route, because
	 * the route ends at a separator facing away from the train, and answers "wait for the route to
	 * be extended". Only a train that already stands at the separator can be in that state, so the
	 * navigation query is made for such a train only, and never on the per-tick hot path.
	 */
	private fun isStandingAwaitingExtension(
		occupant: TrackOccupant,
		to: DynamicRailSemaphore
	): Boolean =
		occupant is Train &&
			occupant.distanceToSignalAhead() <= STANDING_AT_SEPARATOR_TOLERANCE &&
			trainNavigationService.findReservedPathForTrain(occupant.name, to) is PathResult.OwnershipConflict

	// Only inputs that can actually yield a forward reservation need the candidates searched
	// for. findReservationTargetCandidates is a graph walk (BFS + per-candidate path
	// enumeration); running it for FREE and already-extended inputs cost ~9% of fast-sim wall
	// time (#738). The gate is unchanged by Issue #970; only the result widened from the first
	// available target to every evaluated candidate.
	private fun findForwardReservationCandidates(
		to: DynamicRailSemaphore,
		isApproachingThisInput: Boolean,
		pathSetUpTowardThisInput: Boolean,
		pathAlreadyExtendedBeyond: Boolean,
		awaitingRouteExtension: Boolean,
		ownerTrainId: String?
	): List<CandidateTarget> {
		val canReserveForward =
			(!pathAlreadyExtendedBeyond || awaitingRouteExtension) &&
				(isApproachingThisInput || pathSetUpTowardThisInput)
		return if (canReserveForward) {
			// Owner-aware (own blocks count as free) only for the #1060 state: the extension
			// of an awaiting route leads back over the train's own blocks. A not-extended
			// input keeps the plain FREE-only search, exactly as before Issue #1060.
			reservationTargetQuery
				.findReservationTargetCandidates(
					to,
					if (awaitingRouteExtension) ownerTrainId else null
				).map { it.toCandidateTarget() }
		} else {
			emptyList()
		}
	}

	/**
	 * Returns the list of trains currently queued but not yet approved, as published at the
	 * start of the most recent [iteration]. Safe to call from off-kernel threads.
	 *
	 * @since Issue #733 (SP0.11 — Goal 10)
	 */
	fun getQueuedTrains(): List<QueuedTrainObservation> = latestObservation.queuedTrains

	/**
	 * Returns the block-input observations for all inner track blocks, as published at the
	 * start of the most recent [iteration]. Safe to call from off-kernel threads.
	 *
	 * @since Issue #733 (SP0.11 — Goal 10)
	 */
	fun getInnerBlockInputs(): List<BlockInputObservation> = latestObservation.innerBlockInputs

	/**
	 * Returns the block-input observations for all outer track blocks, as published at the
	 * start of the most recent [iteration]. Safe to call from off-kernel threads.
	 *
	 * @since Issue #733 (SP0.11 — Goal 10)
	 */
	fun getOuterBlockInputs(): List<BlockInputObservation> = latestObservation.outerBlockInputs

	/**
	 * Returns the full per-tick observation bundle (queued trains plus inner/outer block
	 * inputs, tick stamp and perception snapshot) as published at the start of the most recent
	 * [iteration], in a single @Volatile read. Safe to call from off-kernel threads.
	 *
	 * Prefer this over calling [getQueuedTrains]/[getInnerBlockInputs]/[getOuterBlockInputs]
	 * separately when a caller needs more than one field together — three independent calls
	 * can observe different sim ticks if the sim thread republishes [latestObservation] in
	 * between, tearing the single-tick guarantee [TickObservation] exists to provide.
	 *
	 * @since Issue #733 (SP0.11 — Goal 10); added by the tearing-fix follow-up
	 */
	fun getLatestObservation(): TickObservation = latestObservation

	/**
	 * [ProvidesDispatchLoopObservation] implementation — lets `:dispatcher-agent`'s Koin wiring
	 * read the latest dispatch-loop observation via
	 * [cz.vutbr.fit.interlockSim.context.DefaultSimulationContext.mainProcess] without naming
	 * [ShuntingLoop] directly (would pull kDisco's `Process` onto its main compile classpath,
	 * Goal 10 dispatcher-cannot-approve-trains fix). Single @Volatile read, same atomicity as
	 * [getLatestObservation].
	 */
	override fun latestDispatchLoopSnapshot(): DispatchLoopSnapshot = latestObservation.toDispatchLoopSnapshot()

	/**
	 * Returns a snapshot of the currently approved (active) trains. Used by the external
	 * [DefaultNetworkPerceptionPort][cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort]
	 * to build
	 * [SimulationSnapshot.trainPositions][cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.trainPositions].
	 *
	 * Safe to call from any thread: the returned list is the immutable copy-on-write snapshot
	 * described on [approwedTrains], so it never changes under the caller. It may already be stale
	 * by the time the caller reads it — the simulation thread publishes a replacement on every
	 * admission and retirement.
	 *
	 * @since Issue #733 (SP0.11 — Goal 10)
	 * @since Issue #994 — returns the published snapshot instead of copying a live mutable list
	 */
	override fun getApprovedTrains(): List<Train> = approwedTrains

	/**
	 * Returns `true` from [startAction] until [interLoopSleep] ends the simulation or
	 * [signalStopped] is called.
	 */
	fun isSimActive(): Boolean = simActive

	/**
	 * Clears the [simActive] liveness flag without touching the kDisco kernel (Issue #1032).
	 *
	 * The GUI manual-stop path never reaches [interLoopSleep]'s end-time branch — the runner
	 * interrupts the simulation thread instead — so the flag would otherwise stay `true`
	 * forever after a manual stop: an in-flight driver cycle would still post its stale
	 * decision. The dispatcher thread itself ends by the stop of its dispatcher runtime
	 * (Issue #1585); this flag is what the driver's post-plan discard guard reads.
	 *
	 * Deliberately does NOT terminate [generator] or stop the env: kernel teardown belongs to
	 * the natural-end branch and to the interrupted thread's own unwinding. Safe to call
	 * from any thread (single @Volatile write); idempotent; a no-op before [startAction]
	 * and after a natural end. [startAction] re-arms the flag, so a stop/start cycle on the
	 * same context works unchanged.
	 */
	fun signalStopped() {
		simActive = false
	}

	/**
	 * The hold table (Issue #1483, ADR part 2 §2.5): evaluated in [iteration] after `expireStaleReservations`
	 * and before the tick's observation is published, and read by clause (c) of [hasActionableWork]. Set it
	 * before `context.run()`; `null` (no hold port) holds nothing. Read on the simulation thread only.
	 */
	var holdEvaluator: TrainHoldEvaluator? = null

	/** The stall deferral of Issues #1675 and #1976, or `null` (the 180 s stop of #943); see [installStallDeferral]. */
	internal var stallDeferral: StallDeferral? = null

	/** Whether [installStallDeferral] was called. */
	val isStallDeferralArmed: Boolean get() = stallDeferral != null

	/**
	 * Arms the stall rule of Issue #1976: a train waits as long as a train ahead can still clear its route, and the
	 * run stops only at a standstill ([StallDeferral]). Every wiring with a dispatcher calls it, before
	 * `context.run()`, on the thread that builds the context. It is never a default: without a dispatcher nobody can
	 * set a route, so such a loop keeps the 180 s stop.
	 */
	fun installStallDeferral() {
		val routing = env.getRoutingServices()
		stallDeferral =
			LoopStallDeferral(
				trains = { approwedTrains },
				holds = { holdEvaluator },
				inputs = { latestObservation.innerBlockInputs + latestObservation.outerBlockInputs },
				targetQuery = reservationTargetQuery,
				discovery = ReservationTargetDiscovery(routing.getTopologyNavigator(), env),
				navigation = trainNavigationService,
				registry = registry
			)
	}

	/**
	 * Whether some train has work that only a dispatcher command can move on (Issue #1485, the predicate of
	 * the watchdog's idle-work trigger; traffic-simulation-expert ruling R3). True when any of these holds:
	 *
	 * - (a) a queued train could be admitted: the queue is not empty and fewer trains than the station
	 *   capacity are approved, so an `approve_train` would pass the capacity gate of [approveQueuedTrain]
	 *   (a queue full to capacity is a correct wait);
	 * - (b) an approved train that has entered (front section set) and not terminated stands still, not in a
	 *   station dwell, with the signal ahead within [STANDING_AT_SEPARATOR_TOLERANCE]
	 *   (`distanceToSignalAhead() <= tolerance`, the test of [isStandingAwaitingExtension]); the code reads
	 *   neither the signal's aspect nor a route, so a train held at a signal that shows free counts too;
	 * - (c) a held train has no route ahead (the hold table of [holdEvaluator]);
	 * - (d) an InOut refuses a train's entry ([hasRefusedEntry], Issue #1457).
	 *
	 * With a stall deferral a train of (b) or (c) is no open work while it waits normally
	 * ([WaitPicture.waitsNormally], Issue #1976): a train ahead will clear its route, or its hold ends without a
	 * command, and none of its routes is free now. A free route that nobody sets is open work, also when another
	 * route of the train is about to clear.
	 *
	 * Reads only kernel state that the simulation thread owns, so the verdict replays. **Simulation thread
	 * only**, at the control step. `false` while the loop is not active ([isSimActive]): before its start and
	 * after its end or stop nothing is actionable (and the InOut workers may not exist yet).
	 */
	fun hasActionableWork(): Boolean = simActive && (canAdmitQueuedTrain() || hasRefusedEntry() || hasStandingWork())

	/** Clauses (b) and (c) of [hasActionableWork]. */
	private fun hasStandingWork(): Boolean {
		val standing =
			approwedTrains.filter(::isStandingAtStopSignal).map { it.name } +
				holdEvaluator?.heldTrainsWithoutRoute().orEmpty()
		if (standing.isEmpty()) return false
		val picture = stallDeferral?.picture() ?: return true
		return standing.any { !picture.waitsNormally(it) }
	}

	/** Clause (a) of [hasActionableWork]: a queued train would pass the capacity gate. */
	private fun canAdmitQueuedTrain(): Boolean = unapprowedTrains.isNotEmpty() && approwedTrains.size < stationCapacity

	/**
	 * Clause (b) of [hasActionableWork]: [train] has a front section, is not terminated, has velocity 0, is in no
	 * station dwell and has `distanceToSignalAhead() <= STANDING_AT_SEPARATOR_TOLERANCE`. It does not read the
	 * aspect or the route. Known limit: it over-counts a train standing before a signal that shows free.
	 */
	private fun isStandingAtStopSignal(train: Train): Boolean =
		train.frontSection != null &&
			!train.terminated() &&
			train.getVelocity() == 0.0 &&
			!train.isStationDwelling &&
			train.distanceToSignalAhead() <= STANDING_AT_SEPARATOR_TOLERANCE

	/** Clause (d) of [hasActionableWork]: some InOut worker refuses a train's entry (Issue #1457). */
	internal fun hasRefusedEntry(): Boolean = env.getInOuts().any { env.getWorkerFor(it).refusedEntry != null }

	/**
	 * Public entry point for the SP0.9 applier to approve a queued train.
	 *
	 * Moves the train named [trainId] from the unapproved queue into the approved set and
	 * activates it. FIFO order is preserved because [RuleBasedDispatcher] walks
	 * [DispatchObservation.unapprovedTrains] in queue order.
	 *
	 * **Idempotency (SP0.11):** if no unapproved train named [trainId] exists (e.g. the
	 * async driver posted a duplicate [cz.vutbr.fit.interlockSim.command.HighLevelCommand.ApproveTrain]
	 * command), the call changes nothing. The answer says so (Issue #1923): the caller reports a refusal, not an
	 * admission. The queue is checked before the capacity, so a repeat at a full station is not told to wait.
	 *
	 * Must be called on the kDisco simulation thread (typically from
	 * [ControlStepListener.onControlStep]).
	 *
	 * @param trainId The name/identifier of the train to approve.
	 * @return [AdmissionOutcome.Admitted], or why nobody was admitted.
	 * @since Issue #731 (SP0.9 — Goal 10); idempotency added in SP0.11
	 */
	fun approveQueuedTrain(trainId: String): AdmissionOutcome {
		val train = unapprowedTrains.firstOrNull { it.name == trainId } ?: return refusalOfNotQueued(trainId)
		// SP2b.9 review follow-up (PR #811): hard capacity gate. approwedTrains is the single
		// source of truth for the number of currently-admitted trains, owned by this sim-thread
		// method. The LLM `approve_train` tool reads an off-thread approved-count snapshot that can
		// go stale within one cycle (multiple tool calls see the same count), so without this gate
		// the LLM path could admit more trains than the station has physical tracks
		// (stationCapacity). (The KoogAgentPlanAdapter admission safety net this comment once named
		// was deleted in SP2c.8, #831, and the adapter has had no rule fallback since #1413.) The
		// rule-based path never hits this branch: it produces exactly `cap - approvedCount`
		// ApproveTrain decisions per cycle. Refusing here is a safe, idempotent no-op — the
		// train stays queued until the dispatcher asks again once a slot frees (terminated
		// trains are pruned from approwedTrains at the start of each iteration); the kernel never
		// re-issues the refused approval by itself (Issue #1627). Enforces the capacity invariant
		// documented on getMaxConcurrentTrains.
		if (approwedTrains.size >= stationCapacity) {
			// Issue #1627: a refused entry is a normal retry, not an error: recordCapacityRefusedEntry
			// keeps the INFO line, the wait events and the capacity-refused record.
			return recordCapacityRefusedEntry(trainId)
		}
		unapprowedTrains.remove(train)
		approwedTrains = approwedTrains + train
		if (capacityRefusedTrains.remove(trainId)) {
			emitRunAccountingEvent(RunAccountingEvent.RefusedEntryWaitEnded(trainId, currentSimulationTime()))
		}
		activate(train)
		return AdmissionOutcome.Admitted
	}

	/** Why a train that is not queued cannot be admitted (Issue #1923). */
	private fun refusalOfNotQueued(trainId: String): AdmissionOutcome.Refused =
		if (approwedTrains.any { it.name == trainId }) {
			AdmissionOutcome.Refused.ALREADY_ADMITTED
		} else {
			AdmissionOutcome.Refused.NOT_QUEUED
		}

	/**
	 * The Start side of [approveQueuedTrain]'s capacity gate (Issue #1627): records the capacity refusal of
	 * [trainId] — on the [capacityRefusedTrains] record and to the run end
	 * ([RunAccountingEvent.RefusedEntryWaitStarted]) — once per wait, with the refusal's one INFO line.
	 *
	 * Public so the apply-time cap refusal of
	 * [cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier] ([ApplyFailureCode.CAP_EXCEEDED_APPLY])
	 * can delegate to it before refusing: with the live active-train count provider wired, that applier
	 * refuses before its callback reaches [approveQueuedTrain], so the gate itself would never fire and the
	 * wait would never open. The wait's End stays the delegation's pair: at the gate's admission side, the
	 * eventual approval of the train. Only a train this loop still queues is recorded, so an applier ask for
	 * an unknown or already-approved train records nothing and gets that reason as the answer (Issue #1923).
	 *
	 * Must be called on the kDisco simulation thread, like the gate it delegates from. The kernel does not
	 * re-issue the refused approval by itself (Issue #1627): the train stays queued until the dispatcher
	 * asks again.
	 *
	 * @return the refusal to report: [AdmissionOutcome.Refused.CAPACITY_FULL] for a queued train, ALREADY_ADMITTED
	 *   for one admitted before and still active, NOT_QUEUED for an unknown name
	 * @since Issue #1627 (Goal 9B SP10.5)
	 */
	fun recordCapacityRefusedEntry(trainId: String): AdmissionOutcome.Refused {
		if (unapprowedTrains.none { queuedTrain -> queuedTrain.name == trainId }) return refusalOfNotQueued(trainId)
		// SP2b.9 review follow-up (PR #811): `approwedTrains` is the single source of truth for the number
		// of currently-admitted trains, owned by this sim-thread method; a full station refuses the ask.
		if (capacityRefusedTrains.add(trainId)) {
			logger.info {
				"refused entry of '$trainId' at t=${currentSimulationTime()} — $stationCapacity train(s) " +
					"already approved (station capacity reached); the train stays queued until the " +
					"dispatcher asks again"
			}
			emitRunAccountingEvent(RunAccountingEvent.RefusedEntryWaitStarted(trainId, currentSimulationTime()))
		}
		return AdmissionOutcome.Refused.CAPACITY_FULL
	}

	/**
	 * Increments the block-transition counter for [trainId].
	 *
	 * Called by [DispatchDecisionApplier][cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier]
	 * on every successful path reservation; the counter previously lived inside `tryReservePath`
	 * (removed by Issue #733).
	 *
	 * @since Issue #733 (SP0.11 — Goal 10)
	 */
	fun incrementBlockTransition(trainId: String) {
		blockTransitionsByTrain[trainId] = (blockTransitionsByTrain[trainId] ?: 0) + 1
		// Goal 6 SP6 (Issue #1304): the same grant for the metrics, which never read this counter.
		emitRunAccountingEvent(RunAccountingEvent.RouteGranted(trainId, currentSimulationTime()))
	}

	/**
	 * Increments the failed-reservation counter.
	 *
	 * Called by [DispatchDecisionApplier][cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier]
	 * on every rejected reservation; the counter previously lived inside `tryReservePath`
	 * (removed by Issue #733). Since Issue #1304 the caller names the train and the refusal, so the
	 * metrics can count the refusal by [FailedReservationKind] without reading this counter.
	 *
	 * @param trainId the train whose route request was refused
	 * @param result the refusal; a [RouteRequestResult.Reserved] is not a refusal and is not counted
	 * @since Issue #733 (SP0.11 — Goal 10); arguments added by Issue #1304 (Goal 6 SP6)
	 */
	fun incrementFailedReservation(
		trainId: String,
		result: RouteRequestResult
	) {
		val kind = FailedReservationKind.of(result) ?: return
		failedReservationsCount++
		emitRunAccountingEvent(RunAccountingEvent.ReservationRefused(trainId, kind, currentSimulationTime()))
	}

	/**
	 * Second half of the control period. Together with the `hold(1.0)` that ends [iteration] this
	 * makes the control tick **2.0 simulated seconds** — see the comment at the end of [iteration].
	 */
	override suspend fun interLoopSleep() {
		if (time() >= endTime) {
			simActive = false // signal the companion driver thread to stop
			// Issue #1304: tell the run end that the end time, not an early stop, ended the run.
			emitRunAccountingEvent(RunAccountingEvent.EndTimeReached(time()))
			generator.terminate()
			env.stop()
			return
		}
		hold(1.0)
	}

	/**
	 * Test-observability instrumentation (#365).
	 *
	 * Downstream consumers (per 2026-04-14 backlog election — see
	 * docs/election/2026-04-14-backlog-election.md):
	 *
	 * High impact (score 2):
	 *   - #366 Individual train movement tests with dedicated test process
	 *   - #195 Phase 4.1: Golden Output Tests
	 *   - #198 Phase 4.4: Regression Testing
	 *   - #197 Phase 4.3: Integration Tests
	 *   - #196 Phase 4.2: Performance Benchmarks
	 *   - #453 Increase test coverage — next volume
	 *
	 * Supporting (score 1):
	 *   - #376 SonarCloud new-code coverage quality gate
	 *   - #187 Goal 7: Simulation Speed Control
	 *   - #435 fast-sim configurable simulation process
	 *
	 * Counters are incremented from existing lifecycle sites; no new
	 * polling loop is introduced.
	 */
	fun getTrainsEntered(): Int = trainsEnteredCount

	/**
	 * The planned trains queued so far, in queue order, with their running numbers (Issue #1590); empty
	 * for a loop without [PlannedArrivals]. Read it after the run or on the simulation thread.
	 */
	fun getPlannedEntryLog(): List<EnteredPlannedTrain> = plannedEntryLog.toList()

	/**
	 * The timetable number of the planned train named [trainName] (Issue #1644): the key of its static train plan row.
	 * `null` for a name this loop never queued as a planned train, and for every train of a loop without
	 * [PlannedArrivals]. Safe from any thread: a train's number is published before any snapshot names the train.
	 */
	fun plannedTrainNumberOf(trainName: String): Int? = plannedTrainNumbers[trainName]

	fun getTrainsExited(): Int = trainsExitedCount

	/**
	 * Issue #1387: exited trains that left by another exit than their timetable's although that exit
	 * was never offered to them as a candidate (class A). Counted at prune time, like [getTrainsExited].
	 */
	fun getWrongOutClassA(): Int = wrongOutClassACount

	/**
	 * Issue #1387: exited trains that left by another exit than their timetable's after that exit
	 * had been offered to them as a candidate (class B, e.g. busy past the #1299 wait bound).
	 */
	fun getWrongOutClassB(): Int = wrongOutClassBCount

	/**
	 * Issue #1387 diagnostic: the class A trains ([getWrongOutClassA]) for which every platform toward
	 * the own exit was busy at one of their picks — the owner's fallback clause, not blind routing.
	 */
	fun getWrongOutClassAFallback(): Int = wrongOutClassAFallbackCount

	/**
	 * Peak number of trains simultaneously approved (holding an admitted slot) at any
	 * observed tick during this run.
	 *
	 * **Safety invariant:** this value never exceeds the admission cap ([stationCapacity]: the
	 * scenario override, else the topology value). With the default topology value the cap is
	 * the physical parallel-track count (2 for `vyhybna.xml`: k1, k2), and a dispatcher letting
	 * a 3rd train in concurrently would leave it no physical track to occupy — an unresolvable
	 * state, not a recoverable "wait and retry" condition. An override above the topology value
	 * is the scenario's risk (see the constructor parameter `maxConcurrentTrains`).
	 */
	fun getMaxConcurrentTrains(): Int = maxConcurrentTrainsCount

	fun getBlockTransitions(trainId: String): Int = blockTransitionsByTrain[trainId] ?: 0

	fun getAllBlockTransitions(): Map<String, Int> = blockTransitionsByTrain.toMap()

	/** Number of dispatcher reservation attempts that failed (Conflict/NoPathExists/AllPathsBlocked). */
	fun getFailedReservations(): Int = failedReservationsCount
}
