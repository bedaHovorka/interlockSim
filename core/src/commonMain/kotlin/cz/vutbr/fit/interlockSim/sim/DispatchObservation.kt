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

import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetCandidate
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading

/**
 * Read-only input to [Dispatcher.decide] — everything a dispatch policy needs to
 * decide what to do this tick, with no callbacks and no live mutable handles.
 *
 * Combines the general-purpose [SimulationSnapshot] (SP0.4, Issue #543) with the
 * unapproved-train queue and the per-block-input facts that [SimulationSnapshot]
 * does not carry (directional reservation state — see [BlockInputObservation]).
 *
 * ## One observation per tick (SP0.11)
 * The shell ([ShuntingLoop]) publishes a single [DispatchObservation] per iteration
 * carrying ALL fields populated at once: the queued trains and both block-input
 * lists are snapshotted together (see [ShuntingLoop.getLatestObservation]). Since
 * Issue #1354 an off-kernel cycle's observation is further the projection of one
 * tick-stamped record, whose [snapshot] belongs to the same tick as those lists.
 * Admission and path-advancement are decided in the same [Dispatcher.decide] call. The
 * historical two-observation pre/post-hold split (Issue #540) was removed by the
 * SP0.11 thin-shell refactor (Issue #733); the `innerBlockInputs`/`outerBlockInputs`
 * defaults remain `emptyList()` only so bare/early callers stay valid.
 *
 * @property snapshot General sense data (signals, block occupancy, train
 *   positions, timetables) at the start of this tick.
 * @property unapprovedTrains Trains queued but not yet approved, in admission
 *   order.
 * @property innerBlockInputs All inputs of every inner track block (RailSemaphore–
 *   RailSemaphore) — one per semaphore end a train could enter the next section
 *   through.
 * @property outerBlockInputs The [DynamicRailSemaphore][cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore]
 *   input of every outer track block (InOut–RailSemaphore) — the semaphore a train
 *   entering from the InOut proceeds toward.
 *
 * @since Issue #729 (SP0.7 — Goal 10)
 */
data class DispatchObservation(
	val snapshot: SimulationSnapshot,
	val unapprovedTrains: List<QueuedTrainObservation>,
	val innerBlockInputs: List<BlockInputObservation> = emptyList(),
	val outerBlockInputs: List<BlockInputObservation> = emptyList()
) {
	/** Number of trains currently approved (active in the simulation). */
	val approvedTrainCount: Int get() = snapshot.trainPositions.size

	companion object {
		/**
		 * Builds an observation whose stub [SimulationSnapshot] carries only [trainPositions]:
		 * semaphores, blocks, timetables and train perceptions are empty. For callers that
		 * convert from a push-based format with no full snapshot, such as `:dispatcher-agent`'s
		 * `DispatcherObservation` (a type `:core` cannot see).
		 *
		 * Every parameter is required on purpose, so a caller cannot silently lose block inputs.
		 *
		 * @param simTime Simulation time (seconds) stamped on the stub snapshot.
		 * @param trainPositions One reading per active (approved) train, so [approvedTrainCount]
		 *   is correct.
		 * @param unapprovedTrains See [DispatchObservation.unapprovedTrains].
		 * @param innerBlockInputs See [DispatchObservation.innerBlockInputs].
		 * @param outerBlockInputs See [DispatchObservation.outerBlockInputs].
		 */
		fun from(
			simTime: Double,
			trainPositions: List<TrainPositionReading>,
			unapprovedTrains: List<QueuedTrainObservation>,
			innerBlockInputs: List<BlockInputObservation>,
			outerBlockInputs: List<BlockInputObservation>
		): DispatchObservation =
			DispatchObservation(
				snapshot =
					SimulationSnapshot(
						simTime = simTime,
						semaphores = emptyList(),
						blocks = emptyList(),
						trainPositions = trainPositions,
						timetables = emptyList(),
						trainPerceptions = emptyList()
					),
				unapprovedTrains = unapprovedTrains,
				innerBlockInputs = innerBlockInputs,
				outerBlockInputs = outerBlockInputs
			)
	}
}

/**
 * A single queued (not yet approved) train, read-only.
 *
 * @property trainId The train's name/identifier.
 * @property destinationInOutName Name of the InOut this train is timetabled to exit
 *   through.
 * @property entryInOutName Name of the InOut this train waits at and enters through: its
 *   `Train.timetableOriginName`, fixed while it is queued (a queued train's timetable is never
 *   reversed). Required on purpose (Issue #1415): the queued train's route can start only here.
 */
data class QueuedTrainObservation(
	val trainId: String,
	val destinationInOutName: String,
	val entryInOutName: String
)

/**
 * Everything a dispatch policy needs to decide whether to extend a reservation
 * toward [towardSemaphoreName], and to which target ([candidateTargets]) — facts
 * computed by the shell from live block/registry state before [Dispatcher.decide] is
 * called; the choice among them is the dispatcher's (Issue #970).
 *
 * [SimulationSnapshot]'s [cz.vutbr.fit.interlockSim.ports.BlockOccupancyReading]
 * only carries `blockId`/`state`/`trainId` — it has no notion of *which input* a
 * block is occupied/reserved toward, or whether a reservation already extends
 * beyond a given semaphore. Those directional facts live here instead.
 *
 * @property blockId Name of the track block.
 * @property towardSemaphoreName Name of the semaphore at this input.
 * @property state Occupancy state of the block.
 * @property ownerTrainId Name of the train associated with this block: the
 *   occupant's name when OCCUPIED, [cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock.trainName]
 *   when RESERVED, `null` when FREE.
 * @property isApproachingThisInput `true` when OCCUPIED and the occupant's
 *   `nextSemaphore()` is the semaphore at this input.
 * @property pathSetUpTowardThisInput `true` when RESERVED and the path is already
 *   set up toward this input (block is reserved from the opposite end).
 * @property pathAlreadyExtendedBeyond `true` when [ownerTrainId]'s reserved path
 *   already extends beyond this input — a further reservation attempt would be a
 *   no-op.
 * @property awaitingRouteExtension `true` when [ownerTrainId] stands at this input's signal
 *   although [pathAlreadyExtendedBeyond]: its stored route runs past the signal but ends at a
 *   separator facing away from the train, so navigation cannot build a leg out of it and holds
 *   the train until the route is extended to the next signal facing it (Issue #1060). The
 *   route is extended beyond the input, yet a further reservation is NOT a no-op, so a
 *   dispatcher treats the input like one that is not extended
 *   ([candidateTargets] is resolved for it). The flag is set for any train that stands at the
 *   signal while navigation answers an ownership conflict — including a foreign-owned block
 *   ahead of an otherwise valid leg, not only the rear-facing-end case. A later reservation
 *   re-validates everything, so a false positive only costs one search. Defaults to `false`.
 * @property candidateTargets Every next separator one section ahead of
 *   [towardSemaphoreName] that the interlocking could set a route to, in the
 *   interlocking's search order (InOuts first), each with its availability
 *   ([CandidateTarget.available]) — the facts the dispatcher chooses from (Issue #970).
 *   The choice itself is [ReservationTargetPolicy.pick]; this list is the **only**
 *   target-selection input a dispatcher gets (Issue #1152 — one target-selection path).
 *   Every candidate listed has been evaluated: a candidate is never reported
 *   `available = false` without the availability check having run.
 *
 *   **Destination-agnostic**: `ReservationTargetQuery.findReservationTargetCandidates`
 *   takes only a start separator, so it cannot know where the train is headed —
 *   like a real interlocking granting *"postav jízdní cestu od X k Y"*, start and
 *   end are given to it; knowing the destination is the dispatcher's job. The dispatcher
 *   gets it as [destinationName]: [ReservationTargetPolicy] takes the train's own exit when it
 *   is an available candidate (Issue #1278); otherwise it prioritises InOuts, so the nearest
 *   exit wins whenever a branch terminating at an InOut competes with one continuing into the
 *   station. On `vyhybna.xml`'s two-InOut passing loop both branches lead to the same exit.
 *
 *   **Populated only where a forward reservation is possible** (Issue #749). The shell
 *   resolves the list exclusively for inputs satisfying
 *   `(!pathAlreadyExtendedBeyond || awaitingRouteExtension) && (isApproachingThisInput || pathSetUpTowardThisInput)`;
 *   for every other input — FREE, not approaching this input, or already extended beyond
 *   it without awaiting an extension ([awaitingRouteExtension]) — the list is empty
 *   **without the search having been run**. Resolving it means a BFS
 *   plus a per-candidate topological-path enumeration
 *   ([PathReservationService.findReservationTargetCandidates][cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery.findReservationTargetCandidates]);
 *   running it for the ~98% of inputs whose value is then discarded cost ~9% of fast-sim
 *   wall time.
 *
 *   An empty list (or one with no available candidate) therefore means *"no
 *   forward-reservation target applies"*, not *"the search found nothing"* — the two are
 *   indistinguishable to a dispatcher, and both call for the same response (no reservation
 *   for this input on this tick), namely
 *   [cz.vutbr.fit.interlockSim.command.HighLevelCommand.NoOp]: the train waits and is reconsidered next tick.
 *   Dispatcher implementations — including future LLM-backed ones — must not read an empty list as evidence
 *   that the track ahead is occupied.
 */
data class BlockInputObservation(
	val blockId: String,
	val towardSemaphoreName: String,
	val state: TrackFacility.State,
	val ownerTrainId: String?,
	val isApproachingThisInput: Boolean,
	val pathSetUpTowardThisInput: Boolean,
	val pathAlreadyExtendedBeyond: Boolean,
	val awaitingRouteExtension: Boolean = false,
	val candidateTargets: List<CandidateTarget> = emptyList(),
	/**
	 * The name of the separator at which [ownerTrainId]'s stored route currently ends, resolved only when
	 * [awaitingRouteExtension] (Issue #1244); `null` otherwise, `null` when [ownerTrainId] has no stored route
	 * (no PathInfo), and `null` when the end has no route-endpoint name. A `null` never matches a pick, so the
	 * guard it feeds stays silent. A [cz.vutbr.fit.interlockSim.command.HighLevelCommand.ReservePath] to this
	 * very name re-grants the route the train already holds: the kernel changes no block and only re-clears the
	 * start signal, which fights the reservation expiry's deferral (STOP) every tick. A dispatcher must not
	 * request it.
	 */
	val heldRouteEndName: String? = null,
	/**
	 * The timetable's `out` InOut of [ownerTrainId] — the station exit the train is scheduled to
	 * leave by — resolved only when [candidateTargets] is non-empty (Issue #1278); `null` otherwise,
	 * and `null` when the owner is not one of the shell's approved trains. [ReservationTargetPolicy.pick]
	 * prefers it among the available station-exit candidates, and waits for it when it is a candidate
	 * but not available ([destinationWaitSeconds], Issue #1299); with `null` the pick keeps the plain order.
	 */
	val destinationName: String? = null,
	/**
	 * How long, in simulation seconds, [ownerTrainId] has waited at this input for [destinationName]
	 * (Issue #1299): set only while that exit is listed in [candidateTargets] but not available
	 * ([ReservationTargetPolicy.isWaitingForOwnExit]) — `0.0` on the first such tick, then the time
	 * since it — and `null` otherwise. The shell keeps the clock, so every dispatcher arm reads the
	 * same wait. [ReservationTargetPolicy.pick] holds out for the own exit while the wait is below
	 * [ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS]; `null` keeps the immediate fallback.
	 * Never set while [ownerAwaitsPlannedDeparture] (Issue #1590): the dwell does not count as a wait,
	 * so the clock starts at the ready second and a blocked own exit cannot steal the ready tick's pick.
	 */
	val destinationWaitSeconds: Double? = null,
	/**
	 * The names of the signal ([SeparatorKind.SEMAPHORE]) candidates in [candidateTargets] from which
	 * [destinationName] is reachable — over the interlocking's next-target lists, transitively, by
	 * topology only (Issue #1387). [ReservationTargetPolicy.pick] prefers an available one of them,
	 * so a train is routed onto a platform track from which its own exit is offered. Empty when
	 * [destinationName] is `null`, when it is itself a station-exit candidate (the #1278/#1299 rules
	 * apply unchanged), and while [awaitingRouteExtension] (the #1244 guard sees the old pick).
	 */
	val destinationReachableVia: Set<String> = emptySet(),
	/**
	 * The signal candidates of [destinationReachableVia] that are signals of [ownerTrainId]'s planned station
	 * track (Issue #1590; traffic-simulation-expert ruling, decision 4): [ReservationTargetPolicy.pick] takes the
	 * first available one before any other signal toward the own exit, and never waits for one. Empty for a train
	 * without a planned station track, and whenever [destinationReachableVia] is.
	 */
	val plannedVia: Set<String> = emptySet(),
	/**
	 * `true` when this input is a station-track input and [ownerTrainId] still awaits its planned departure
	 * (`Train.awaitsPlannedDeparture`, Issue #1590; ruling decision 6): no route is set beyond this departure signal
	 * before the ready second. [ReservationTargetPolicy.eligibleTarget] returns `null` while it holds, and
	 * [RouteRequestAdmission.admits] refuses a request with `TRAIN_DWELLING`. Defaults to `false`.
	 */
	val ownerAwaitsPlannedDeparture: Boolean = false,
	/**
	 * The second [ownerTrainId] is ready to depart from its planned stop (`Train.plannedReadySecond`), once it is
	 * known (the train stands); `null` otherwise. Read only for the `TRAIN_DWELLING` refusal text (Issue #1590).
	 */
	val ownerReadySecond: Double? = null,
	/**
	 * The names of the signal ([SeparatorKind.SEMAPHORE]) candidates in [candidateTargets] that lead onto a station
	 * track whose usable length (`Station.StationBlock.usableLengthMetres`) is less than [ownerTrainId]'s length
	 * (Issue #1640; traffic-simulation-expert ruling, fork B): standing on it would foul the clearance point.
	 * [ReservationTargetPolicy] drops them before every step, so such a track is never picked, preferred or waited
	 * for. Empty (the default) on every shipped network: every station track is 100 m and every train 40 m.
	 */
	val tooShortVia: Set<String> = emptySet()
)

/**
 * The kind of separator a [CandidateTarget] names — the only two kinds the interlocking's
 * forward search returns (see `findNextSemaphoresVia`).
 *
 * @since Issue #970
 */
enum class SeparatorKind {
	/** A station exit ([cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut]) — a terminal route end. */
	IN_OUT,

	/** A forward-facing signal ([cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore]). */
	SEMAPHORE
}

/**
 * One separator the interlocking could set a route to from a block input, with the result of
 * its availability check — a fact the shell reports and the dispatcher chooses from through
 * [ReservationTargetPolicy] (Issue #970).
 *
 * @property name The separator's name — a legal route endpoint, never a block id.
 * @property kind Whether [name] is a station exit or a signal.
 * @property available `true` when a physically legal route to [name] exists whose blocks are all
 *   FREE (or owned by the reserving train, for the Issue #1060 extension case). Always the result
 *   of a real check: a candidate is never listed as unavailable without having been evaluated.
 * @since Issue #970
 */
data class CandidateTarget(
	val name: String,
	val kind: SeparatorKind,
	val available: Boolean
)

/**
 * The observation fact for one [ReservationTargetCandidate]: its separator's name and
 * [SeparatorKind], carried across the pure [Dispatcher] seam as plain values. A
 * [DynamicInOut] becomes a [SeparatorKind.IN_OUT], a [DynamicRailSemaphore] a
 * [SeparatorKind.SEMAPHORE] — the only separator kinds
 * [ReservationTargetQuery.findReservationTargetCandidates] returns.
 *
 * Any other separator class (a switch, say — never a legal route endpoint) is a programming
 * error, not a fact to hide: silently dropping it would shrink the dispatcher's only
 * target-selection input without a trace, so this fails loudly instead (Issue #1152).
 *
 * @throws IllegalStateException when [ReservationTargetCandidate.separator] is neither a
 *   [DynamicInOut] nor a [DynamicRailSemaphore].
 * @since Issue #1152 (SP5 — Goal 1B), extracted from `ShuntingLoop` so the failure is testable
 */
internal fun ReservationTargetCandidate.toCandidateTarget(): CandidateTarget =
	when (val separator = this.separator) {
		is DynamicInOut -> {
			CandidateTarget(separator.name, SeparatorKind.IN_OUT, available)
		}

		is DynamicRailSemaphore -> {
			CandidateTarget(separator.name, SeparatorKind.SEMAPHORE, available)
		}

		else -> {
			error(
				"Unknown reservation target separator type: ${separator::class.simpleName ?: "unknown"} — " +
					"only DynamicInOut and DynamicRailSemaphore can be reported as candidate targets"
			)
		}
	}

/** The route-endpoint name of a separator, as [CandidateTarget.name] and
 * [cz.vutbr.fit.interlockSim.command.HighLevelCommand.ReservePath] spell it. */
internal fun DynamicPathSeparator.routeEndpointName(): String? =
	when (this) {
		is DynamicInOut -> name
		is DynamicRailSemaphore -> name
		else -> null
	}
