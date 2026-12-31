/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 *
 * Dispatcher observation model.
 *
 * The canonical push-based snapshot published each tick by
 * [DispatcherObservationProjector] and consumed by the control loop and renderers.
 * All types in this package are immutable, deterministically ordered data classes
 * — see [DispatcherObservation] for the full contract.
 */
package cz.vutbr.fit.interlockSim.dispatcher.observation

import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import java.security.MessageDigest

/**
 * Lifecycle phase of one train as seen by the dispatcher control loop.
 *
 * - [QUEUED] — generated but not yet approved (admitted) onto the network.
 * - [RUNNING] — approved and moving (`velocityMps > 0`).
 * - [DWELLING] — approved, stopped, and the stop is a **commanded station dwell**
 *   ([cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading.isStationDwelling]).
 * - [HELD] — approved, stopped, and the stop is **not** a commanded station dwell —
 *   typically blocked at a `STOP` signal awaiting a path.
 * - [EXITED] — was queued or active on the previous captured tick and is present in
 *   neither list this tick. Emitted exactly once, the tick the train disappears, using
 *   its last known [TrainView] fields (see [DispatcherObservationProjector] KDoc).
 */
enum class TrainPhase { QUEUED, RUNNING, DWELLING, HELD, EXITED }

/**
 * One train's state as pushed to the dispatcher on one tick.
 *
 * @property trainId Train identifier (e.g. `"Train #1"`).
 * @property phase Current lifecycle phase, see [TrainPhase].
 * @property frontSectionName Block currently containing the train's front, or `null` if
 *   not yet entered (queued trains, or a train just approved this tick).
 * @property velocityMps Current speed in m/s. `0.0` for queued/exited trains.
 * @property accelerationMps2 Current acceleration in m/s². `0.0` for queued/exited trains.
 * @property destinationInOutName Name of the InOut the train aims to reach on this leg.
 * @property signalAheadName Name of the next semaphore ahead, or `null` if no path is set.
 * @property signalAheadAspect [Signal] aspect of the next semaphore ahead, or `null`.
 * @property distanceToSignalAheadMetres Distance from the train's front to the next semaphore.
 * @property waitingSinceSimTime Simulation time this train started its **current** wait
 *   ([TrainPhase.QUEUED] or [TrainPhase.HELD]/[TrainPhase.DWELLING]), or `null` when not
 *   currently waiting (running, or exited). See [DispatcherObservationProjector] for the
 *   statefulness this requires.
 * @property waitSeconds `simTime - waitingSinceSimTime`, or `0.0` when not currently waiting.
 * @property originInOutName The InOut the train's timetable enters at, or `null` when the snapshot
 *   carries no timetable for it (always for a queued train). `ActionValidator` reads it for the
 *   not-yet-entered origin rule of [cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.legalOriginsOf]
 *   (Issue #1414).
 */
data class TrainView(
	val trainId: String,
	val phase: TrainPhase,
	val frontSectionName: String?,
	val velocityMps: Double,
	val accelerationMps2: Double,
	val destinationInOutName: String,
	val signalAheadName: String?,
	val signalAheadAspect: Signal?,
	val distanceToSignalAheadMetres: Double,
	val waitingSinceSimTime: Double?,
	val waitSeconds: Double,
	val originInOutName: String? = null
)

/**
 * One track block's occupancy state on one tick.
 *
 * @property blockId Stable block identifier ([cz.vutbr.fit.interlockSim.util.BlockIdentity.stableBlockId]).
 * @property state Current occupancy state.
 * @property occupantTrainId Train that owns (reserved or occupies) this block, `null` when [state]
 *   is [TrackFacility.State.FREE].
 */
data class BlockView(
	val blockId: String,
	val state: TrackFacility.State,
	val occupantTrainId: String?
)

/**
 * One switch's dynamic state on one tick.
 *
 * @property switchName Switch name as configured in the railway XML.
 * @property position Current [RailSwitch.Conf] (`MAIN`/`BRANCH`).
 * @property lockedByTrainId Train that currently owns/locks this switch
 *   ([cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry.getSwitchOwner]),
 *   or `null` when unlocked.
 */
data class SwitchView(
	val switchName: String,
	val position: RailSwitch.Conf,
	val lockedByTrainId: String?
)

/**
 * One semaphore's aspect on one tick.
 *
 * @property name Semaphore name.
 * @property aspect Current [Signal] indication.
 * @property authorizedFrom Segment name travel is authorized from, or `null` when not allowing.
 * @property authorizedTo Segment name travel is authorized to, or `null` when not allowing.
 */
data class SignalView(
	val name: String,
	val aspect: Signal,
	val authorizedFrom: String?,
	val authorizedTo: String?
)

/**
 * One train's active path reservation on one tick.
 *
 * @property trainId Owning train identifier.
 * @property fromEndpointName Name of the separator the reservation starts from, or `null` if
 *   the underlying [cz.vutbr.fit.interlockSim.objects.paths.PathInfo.start] is a separator type
 *   this projection does not name (defensive; every separator type in `vyhybna.xml` is named).
 * @property targetName Name of the separator the reservation is set toward. Empty string in the
 *   same defensive case as [fromEndpointName] — never `null`, matching the non-nullable contract
 *   [cz.vutbr.fit.interlockSim.objects.paths.PathInfo.target] itself guarantees (a reservation
 *   always has a target).
 * @property blockIds Reserved blocks **in physical route order** (start to target). This list is
 *   deliberately **not** alphabetically sorted like the other [DispatcherObservation] lists — it
 *   is backed by [cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry.getBlocks],
 *   itself an insertion-ordered `List` (not a `Set`), so it is already deterministic for a given,
 *   deterministic simulation run; re-sorting it alphabetically would destroy route-order
 *   information for no reproducibility gain.
 */
data class ReservationView(
	val trainId: String,
	val fromEndpointName: String?,
	val targetName: String,
	val blockIds: List<String>
)

/**
 * One queued (not yet approved) train on one tick.
 *
 * @property trainId Train identifier.
 * @property destinationInOutName Name of the InOut this train aims to reach once admitted.
 * @property queuedSinceSimTime Simulation time this train first appeared in the queue. See
 *   [DispatcherObservationProjector] for the statefulness this requires — this value is not
 *   carried by [cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation] itself.
 * @property entryInOutName Name of the InOut this train waits at and enters through
 *   ([cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation.entryInOutName], Issue #1415). Read by
 *   the origin rule only; no prompt or renderer reads it.
 */
data class QueuedTrainView(
	val trainId: String,
	val destinationInOutName: String,
	val queuedSinceSimTime: Double,
	val entryInOutName: String
)

/**
 * Correlated outcome of one applied actuator command, pushed into the next tick's perception
 * prompt so the agent always learns what actually happened — closing the fire-and-forget gap.
 *
 * Every outcome carries a [CommandId] that was issued at queue-post time (driver thread) and
 * looked up by identity in [cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap] on the
 * sim thread when the decision was applied. This one-to-one correlation is how the agent can
 * connect "I issued `request_route T-087 -> InOut-B`" to "that request was CONFLICTED because
 * block W2 is held by T-042".
 *
 * ## tickIndex attribution
 *
 * [tickIndex] is the [CommandCorrelationMap.newCycle] cycle counter value at the time the
 * command was posted — a diagnostic stamp of the originating driver cycle. It is **not** used
 * by [DispatcherObservationProjector] to filter draining: next-tick semantics come from the
 * call order in `ShuntingLoop.iteration()` (capture runs before the control step that publishes
 * new outcomes), so the projector drains the whole ring each tick. [tickIndex] remains
 * available for consumers to detect gaps via [CommandId] discontinuities.
 *
 * @property id Correlation key issued at queue-post time.
 * @property tickIndex Driver-thread cycle counter value at the time the command was posted.
 */
sealed interface AppliedOutcome {
	val id: CommandId
	val tickIndex: Long

	/** `request_route` succeeded; the full path from [fromEndpointName] to [toEndpointName] is now locked. */
	data class Reserved(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		val blocksCount: Int,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/** `request_route` failed because all paths between the endpoints were physically blocked. */
	data class Blocked(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		val attemptedPaths: Int,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/** `request_route` failed because a competing train holds a block on every candidate path. */
	data class Conflicted(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		/** Name of the conflicting block, or `null` when not determinable from the result. */
		val blockName: String?,
		val existingOwner: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/** `request_route` failed because the station topology contains no path between the endpoints. */
	data class NoRoute(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/**
	 * `request_route` was refused before pathfinding because [endpointName] — one of
	 * [fromEndpointName]/[toEndpointName] — is not an endpoint of this network. No topology search
	 * ran, so this is not [NoRoute]; the agent has to name an endpoint that exists.
	 *
	 * @since Issue #973
	 */
	data class UnresolvedEndpoint(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		/** The requested endpoint name the kernel could not resolve, verbatim. */
		val endpointName: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/**
	 * `request_route` failed because the requested origin is not contiguous with the train's own
	 * position: it bounds none of the blocks the train holds or occupies, so the train could
	 * never have reached the route.
	 *
	 * Unlike [Blocked], retrying the identical request is futile while the train stays put — the
	 * agent has to name a different origin, which is why [reason] is carried verbatim from
	 * `DefaultPathReservationService`: it already names the offending origin and every legal
	 * alternative for this train.
	 */
	data class OriginNotContiguous(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		/** English explanation from the reservation kernel, naming the legal origins. */
		val reason: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/**
	 * `request_route` failed because the candidate that came closest was **permanently**
	 * impossible, not merely busy; the impossibility classes are listed on
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.GeometricallyImpossible].
	 *
	 * Unlike [Blocked], retrying the identical request is futile while the network topology and
	 * signal facings stay as they are — the agent has to ask for a different route, which is why
	 * [reason] is carried verbatim from `DefaultPathReservationService`.
	 *
	 * @since Issue #903
	 */
	data class GeometricallyImpossible(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		/** English explanation from the reservation kernel naming the impossibility class. */
		val reason: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/**
	 * `request_route` failed because every candidate either diverges from the route the train already
	 * holds or is geometrically impossible, with at least one divergent candidate. The stored route
	 * ends at [heldTarget]. No block was busy and nothing was reserved, thrown or cleared.
	 *
	 * Unlike [Blocked], retrying the identical request is futile: the agent has to extend from
	 * [heldTarget] or `cancel_route` first (Issue #1066).
	 */
	data class DivergesFromHeldRoute(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		/** Name of the stored route's target separator. */
		val heldTarget: String,
		/** English explanation from the reservation kernel. */
		val reason: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/**
	 * `request_route` was planned on an earlier snapshot and a precondition it needs no longer held at the
	 * drain (Issue #1465): the origin, a section, a switch or the route changed. Nothing was reserved.
	 * Retrying the identical plan is futile; the agent has to plan again on a fresh snapshot.
	 *
	 * Unreachable today: no applier passes a precondition yet.
	 */
	data class PreconditionChanged(
		val trainId: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		/**
		 * The port's typed denial, whole: the changed element (`conflictAt`), the blocking train
		 * (`blockedBy`) and the ticks N and D, for a re-planner reading the outcome channel.
		 */
		val denial: Denial.PreconditionChanged,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome {
		/** The denial's English detail, naming N, D and the changed element. */
		val reason: String get() = denial.detail
	}

	/**
	 * `cancel_route` completed; [anyReleased] is `true` if at least one block was released.
	 *
	 * [deferredBlockIds] non-empty (Issue #1050) means the release is not complete: every block not
	 * listed was freed, and the listed blocks were kept (semantics:
	 * [cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort.releaseRouteDetailed]). The apply result
	 * cannot tell the reachable cases apart, so the rendered text states only route-level truths
	 * (Issue #1244):
	 *
	 * - the kept blocks are those the train stands on or may still enter, or the whole route when the
	 *   release cannot yet cut it past them (Issue #1242);
	 * - a repeated `cancel_route` frees nothing more until the train has moved on or the kept
	 *   blocks' booking windows have closed;
	 * - extending the route is how to move the train on.
	 *
	 * Residual: a kept block whose own release failed (a WARN'd internal failure of the
	 * `releaseAllBut` drop) lands in neither list, so "every other block was freed" does not
	 * account for it.
	 *
	 * [refused] is the port's `RouteRelease.refused` (Issue #1258): the `RELEASE_REFUSED` denial when the release
	 * was refused (nothing changed; a repeat changes nothing until the train moves), `null` for a release that
	 * freed blocks or deferred part of the route. The rendered text does not read it yet: a prompt change that
	 * uses it needs its own measurement round (#1255).
	 */
	data class Released(
		val trainId: String,
		val anyReleased: Boolean,
		val deferredBlockIds: List<String> = emptyList(),
		override val id: CommandId,
		override val tickIndex: Long,
		val refused: Denial? = null
	) : AppliedOutcome

	/**
	 * `approve_train` was processed at apply time on the simulation thread.
	 *
	 * - [admitted] = `true`, [reason] = `null`: the train left the queue and was admitted
	 *   (`ShuntingLoop.approveQueuedTrain`).
	 * - [admitted] = `false`, [reason] = [ApplyFailureCode.CAP_EXCEEDED_APPLY]: the train is queued and the
	 *   station was at full capacity when this command was drained. The agent should wait for an active
	 *   train to exit before retrying.
	 * - [admitted] = `false`, [reason] = [ApplyFailureCode.APPROVE_REJECTED]: the train is admitted already or is
	 *   not in the queue (Issue #1923), also at a full station. A retry does not help.
	 *
	 * **The V1 cycle message is frozen** (owner ruling on Issue #1923): it does not show this outcome's reason. It keeps
	 * the line of the time before #1923, which depended only on [liveCapReached].
	 *
	 * The authoritative cap check runs on the sim thread, so two commands posted in the same
	 * driver tick that both passed the stale-snapshot [ActionValidator] check are resolved
	 * correctly in FIFO order: the first is admitted, the second receives
	 * [ApplyFailureCode.CAP_EXCEEDED_APPLY].
	 */
	data class Approved(
		val trainId: String,
		val admitted: Boolean,
		/**
		 * The machine-readable reason when [admitted] is `false`; `null` only for a refusal whose code has no
		 * [ApplyFailureCode]. Always `null` when [admitted] is `true`.
		 */
		val reason: ApplyFailureCode? = null,
		override val id: CommandId,
		override val tickIndex: Long,
		/**
		 * Whether the applier's live cap check found the count at the cap when it refused (the check asks the loop's
		 * queue gate first; the gate's answer can be a not-in-queue refusal, Issue #1923). The commit path sets it
		 * to `false`: a refusal of the loop itself, also of its capacity gate, is not the applier's live cap check.
		 * Old constructions omit it and fall back to [reason] being [ApplyFailureCode.CAP_EXCEEDED_APPLY]. Read by
		 * the frozen V1 line only.
		 */
		val liveCapReached: Boolean = reason == ApplyFailureCode.CAP_EXCEEDED_APPLY
	) : AppliedOutcome

	/**
	 * The decision was dropped because [NetworkActuatorPort] threw an
	 * [IllegalArgumentException] (e.g. the LLM hallucinated an endpoint name that
	 * doesn't exist in this station), or because the port refused a route for a train that is
	 * neither queued nor active (`RouteRequestResult.UnknownTrain`, Issue #1459). The command was
	 * **not** applied.
	 */
	data class DroppedInvalid(
		/** Tool name that produced the command (e.g. `"request_route"`, `"cancel_route"`). */
		val commandType: String,
		val trainId: String,
		val message: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/**
	 * The command reached its drain too late and was refused with `STALE_SNAPSHOT` (Issue #1481; command-model
	 * ADR part 1 §2): it was planned on a snapshot more than K control steps older than the drain. Nothing was
	 * carried out. It is a pacing outcome, not a defect of the plan: the agent plans again on its fresh
	 * observation. The rendered line names the code and the class only; N, D and K are never shown to the agent
	 * (ADR part 1 §3.2).
	 */
	data class Stale(
		/** Tool name that produced the command (e.g. `"request_route"`, `"approve_train"`). */
		val commandType: String,
		val trainId: String,
		/** The drain's typed denial, whole, for a reader of the outcome channel. */
		val denial: Denial.Stale,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome

	/**
	 * The one outcome of a parent command whose translation has several low-level commands (Issue #1572, ruling
	 * R37 Q1; a V2 `reroute` is a `ReleaseRoute` and a `SetRoute`). Every V1 command translates to one command and
	 * keeps its own outcome type and text, so no V1 cycle message carries this line.
	 *
	 * The parent is [applied] only if every part was carried out. Otherwise [denial] is the first refusal in drain
	 * order (a stale batch, a held reroute replacement, a refused part or a part that never reached the drain), and
	 * [stillChanged] names what the parts carried out before and after it changed, read from their success stamps;
	 * an applied parent names them too.
	 */
	data class ParentOutcome(
		/** Tool name of the parent command (e.g. `"reroute"`). */
		val commandType: String,
		val trainId: String,
		val applied: Boolean,
		/** The first refusal in drain order; `null` exactly when [applied]. */
		val denial: Denial?,
		/** What the carried-out parts changed, in drain order (e.g. `"route R1 released"`). */
		val stillChanged: List<String>,
		override val id: CommandId,
		override val tickIndex: Long,
		/**
		 * The V2 tool call the parent stands for, with the model's own arguments (Issue #1639, e.g.
		 * `reroute(Train 5, k5)`); `null` for a parent with a V1 decision. A line with a call is headed by it.
		 */
		val call: String? = null,
		/**
		 * For a refused multi-route `set_route` (Issue #1639): the target of the first refused route, and the signal
		 * where the train stands (the end of the last granted route, or the start signal of a chain refused at its
		 * first route); `null` when no route part was refused or set.
		 */
		val firstRefusedTo: String? = null,
		val standsAt: String? = null
	) : AppliedOutcome

	/**
	 * The one outcome line of a V2 tool call (Issue #1588; agent-architect, 2026-12-08): headed by the V2 tool name
	 * and the model's own arguments ([call], e.g. `set_route(Train 5, k5)`), then what came of it. A granted
	 * `set_route` names its route id ([routeId]); a `cancel_route` whose train is in approach is [deferred]: its
	 * start signal is at STOP and the approach-locked sections stay reserved.
	 */
	data class CommandOutcome(
		/** The V2 tool call as the model made it: tool name and its own arguments. */
		val call: String,
		val applied: Boolean,
		/** The refusal; `null` exactly when [applied]. */
		val denial: Denial?,
		/** The id of the route a granted `set_route` set, when it is known. */
		val routeId: String? = null,
		/** Whether a granted `cancel_route` put its signal to STOP and deferred the release. */
		val deferred: Boolean = false,
		override val id: CommandId,
		override val tickIndex: Long,
		/**
		 * What a route release came to (Issue #1630, the `refused` flag of #1258): `null` for a call that released
		 * no route (a `set_route`, a `renew_route`, an emergency cancel).
		 */
		val releaseEnd: ReleaseEnd? = null,
		/**
		 * What an emergency cancel came to at the drain (Issue #1728, ADR part 2 §2.6); `null` for any other call, and
		 * for an emergency cancel the kernel refused outright, whose line is its refusal.
		 */
		val emergencyEnd: EmergencyEnd? = null,
		/** The signal an emergency cancel of an entered route put to STOP ([EmergencyEnd.KEPT_ENTERED]). */
		val stopSignal: String? = null
	) : AppliedOutcome

	/**
	 * What an emergency `cancel_route` came to when the kernel did not refuse it outright (Issue #1728; ADR part 2
	 * §2.6, rows E2 and E3): the signal is at STOP in every case.
	 */
	enum class EmergencyEnd {
		/** The route was not entered and every block was freed. */
		RELEASED,

		/** The route was not entered; the blocks the train may still enter were kept. */
		DEFERRED,

		/** The route was not entered; the release half was refused (an untrimmable chain), the STOP stands. */
		RELEASE_REFUSED,

		/** The route was entered: the next signal ahead is at STOP and the release half was refused. */
		KEPT_ENTERED
	}

	/**
	 * What a V2 route release came to (Issue #1630): the three end words of its outcome line, `released`,
	 * `deferred (signals reset, blocks kept)` and `refused (nothing changed)`. A partial release is deferred.
	 */
	enum class ReleaseEnd {
		/** Every block of the route was freed. */
		RELEASED,

		/** The signals were reset to STOP and the blocks the train stands on or may still enter were kept. */
		DEFERRED,

		/** The release was refused (`RELEASE_REFUSED`): nothing changed. */
		REFUSED
	}

	/**
	 * A V2 call the operator rejected in its SEMI_AUTO row (Issue #1630; #1619 ruling F4): not a denial, so it has no
	 * code and no class. Its line reads "rejected by operator", headed by the call as the model made it. A V1 decision
	 * the operator rejected publishes no outcome, as before, so the V1 cycle message stays byte-equal.
	 */
	data class OperatorRejected(
		/** The V2 tool call as the model made it: tool name and its own arguments. */
		val call: String,
		override val id: CommandId,
		override val tickIndex: Long
	) : AppliedOutcome
}

/**
 * One immutable, deterministic, sim-thread-captured snapshot of everything the Goal 10
 * dispatcher control loop needs to render, annotate, and validate the next decision. This
 * replaces query-tool-based perception with a single pushed value.
 *
 * ## Sorting (P8 reproducibility)
 *
 * Every entity list ([trains], [blocks], [switches], [signals], [reservations], [queued]) is
 * sorted by its documented natural key (see each view type's KDoc) by
 * [DispatcherObservationProjector] before publication. Unsorted collections are "the classic
 * silent source of non-reproducible prompts": a `HashMap`/`HashSet`-backed iteration order is a
 * JVM implementation detail, not a simulation invariant, and would make two byte-identical
 * simulation runs render different prompts. [ReservationView.blockIds] is the one deliberate
 * exception — see its KDoc.
 *
 * @property tick Monotonically increasing publish-sequence number, incremented once per
 *   [DispatcherObservationProjector.captureOnSimThread] call. `0` for [EMPTY].
 * @property simTime Simulation time (seconds) this observation was captured at.
 * @property trains Every queued, active, or just-exited train. Sorted by [TrainView.trainId].
 * @property blocks Every track block's occupancy. Sorted by [BlockView.blockId].
 * @property switches Every named switch's position and lock owner. Sorted by [SwitchView.switchName].
 * @property signals Every semaphore's aspect. Sorted by [SignalView.name].
 * @property reservations Every active path reservation. Sorted by [ReservationView.trainId].
 * @property queued Every train waiting for admission. Sorted by [QueuedTrainView.trainId].
 * @property activeCount Number of currently approved (active) trains —
 *   `snapshot.trainPositions.size`, identical to
 *   [cz.vutbr.fit.interlockSim.sim.DispatchObservation.approvedTrainCount].
 * @property capacity Station capacity (maximum concurrently active trains). Defaults to
 *   [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS], the same constant
 *   [cz.vutbr.fit.interlockSim.sim.ShuntingLoop]'s hard admission gate and `approve_train`'s tool
 *   guard use, so every consumer of "capacity" in this codebase agrees by default.
 * @property appliedOutcomes Outcomes of previously queued actuator commands correlated back to
 *   this tick. Populated by [DispatcherObservationProjector] when an
 *   [cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel] is wired. Always empty when no
 *   channel is wired (headless / rule-based-only runs).
 * @property innerBlockInputs Directional block-input observations for all **inner** track blocks
 *   (RailSemaphore–RailSemaphore bounded). Populated by [DispatcherObservationProjector] from
 *   [cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort.snapshot] on each sim tick.
 *   Consumed by `RuleBasedEmissionStrategy` (until Issue #1620 removed it) to convert a
 *   [DispatcherObservation] back into a
 *   [cz.vutbr.fit.interlockSim.sim.DispatchObservation] for [cz.vutbr.fit.interlockSim.sim.Dispatcher.decide].
 *   Defaults to [emptyList] so existing callers predating this field are unaffected.
 * @property outerBlockInputs Directional block-input observations for all **outer** track blocks
 *   (InOut–RailSemaphore bounded). Same contract as [innerBlockInputs].
 */
data class DispatcherObservation(
	val tick: Long,
	val simTime: Double,
	val trains: List<TrainView>,
	val blocks: List<BlockView>,
	val switches: List<SwitchView>,
	val signals: List<SignalView>,
	val reservations: List<ReservationView>,
	val queued: List<QueuedTrainView>,
	val activeCount: Int,
	val capacity: Int,
	val appliedOutcomes: List<AppliedOutcome>,
	/**
	 * Directional block-input observations for all **inner** track blocks. Populated by
	 * [DispatcherObservationProjector] from [cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort]
	 * on each sim tick. Defaults to [emptyList] for backwards compatibility with callers that
	 * pre-date this field (renderers, tests, earlier scaffolding).
	 */
	val innerBlockInputs: List<BlockInputObservation> = emptyList(),
	/**
	 * Directional block-input observations for all **outer** track blocks. Same contract as
	 * [innerBlockInputs].
	 */
	val outerBlockInputs: List<BlockInputObservation> = emptyList()
) {
	/**
	 * Stable content hash of this observation, suitable as the ring-buffer digest key. Two
	 * [DispatcherObservation] values that are structurally [equals] always produce the same
	 * digest, and the reverse holds in practice (SHA-256 over the canonical [toString]):
	 * a Kotlin data class [toString] enumerates every property, in declaration order, using each
	 * nested value's own (equally deterministic) `toString` — so nothing in this value's shape
	 * can change without changing the digest.
	 *
	 * The digest includes the queued trains' entry InOut since #1415; the RECENT TICKS `d=` value
	 * changes for any tick with a queued train.
	 */
	fun digest(): String {
		val bytes = MessageDigest.getInstance("SHA-256").digest(toString().toByteArray(Charsets.UTF_8))
		return bytes.joinToString(separator = "") { byte -> "%02x".format(byte) }
	}

	companion object {
		/**
		 * Safe default published by [DispatcherObservationProjector.latest] before the first
		 * [DispatcherObservationProjector.captureOnSimThread] call. Carries no live state — every
		 * list is empty, `tick` is `0`, `activeCount` is `0` — so a well-behaved consumer reads it
		 * as "nothing to do yet", the same contract [cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.EMPTY]
		 * and [cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot.EMPTY] already establish for
		 * their respective sense values.
		 */
		val EMPTY: DispatcherObservation =
			DispatcherObservation(
				tick = 0L,
				simTime = 0.0,
				trains = emptyList(),
				blocks = emptyList(),
				switches = emptyList(),
				signals = emptyList(),
				reservations = emptyList(),
				queued = emptyList(),
				activeCount = 0,
				capacity = RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS,
				appliedOutcomes = emptyList()
			)
	}
}

/**
 * The **only** type downstream code (renderers, annotators, validators) may depend on for
 * dispatcher perception. Never depend on [DispatcherObservationProjector] directly outside its
 * own wiring/tests: depending on this narrower interface instead is what lets a future
 * compressed Praha projection be substituted later without touching any consumer.
 */
fun interface DispatcherObservationSource {
	/**
	 * Returns the most recently published [DispatcherObservation]. Off-thread-safe: safe to call
	 * from any thread, including the agent-driver thread, at any time. Never blocks, never throws,
	 * and never reads live simulation state directly — it returns whatever
	 * [DispatcherObservationProjector.captureOnSimThread] last published, or
	 * [DispatcherObservation.EMPTY] before the first publish.
	 */
	fun latest(): DispatcherObservation
}
