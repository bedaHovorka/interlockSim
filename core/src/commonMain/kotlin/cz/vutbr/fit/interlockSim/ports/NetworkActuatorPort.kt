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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * Actuator port for the dispatcher agent's network-control commands.
 *
 * This is one of two actuator port interfaces introduced by SP0.3 (Issue #542) to give
 * agents a stable, kernel-independent surface for effecting changes in the simulation.
 * The port forms the **"act"** side of the dispatcher agent's sense → decide → act loop.
 *
 * ## Responsibility
 *
 * The dispatcher acts on the railway *infrastructure* rather than on individual trains:
 *
 * 1. **Route requests** — ask the interlocking to find and atomically reserve a free
 *    end-to-end path from one InOut to another for a named train.
 * 2. **Route release** — free the blocks a train holds when its journey ends or it
 *    reverses (the symmetric counterpart of route requests).
 * 3. **Switch commands** — directly set a named rail switch to [RailSwitch.Conf.MAIN]
 *    or [RailSwitch.Conf.BRANCH] position.
 * 4. **Signal commands** — directly set a named semaphore to a given [Signal] aspect.
 *
 * ## String-based identifiers
 *
 * All methods identify network elements by their string names rather than by live domain
 * objects.  This design choice:
 * - Makes the interface naturally serialisable for LLM tool-call JSON payloads.
 * - Keeps the `:dispatcher-agent` module free of compile-time dependencies on
 *   internal wrapper types (`DynamicRailSwitch`, `DynamicRailSemaphore`, …).
 * - Lets test doubles and LLM adapters be written without instantiating simulation
 *   objects.
 *
 * ## Safety guarantee
 *
 * Implementations **must** route all commands through the interlocking's safety logic
 * (lock checks, path compatibility, signal-direction validation).  The interface
 * contracts only the *request*; whether it is honoured is decided by the interlocking.
 *
 * ## Usage example
 *
 * ```kotlin
 * class RuleBasedDispatcherAdapter(private val actuator: NetworkActuatorPort) {
 *     fun setUpRouteForTrain(trainId: String, entry: String, exit: String) {
 *         when (val result = actuator.requestRoute(trainId, entry, exit)) {
 *             is RouteRequestResult.Reserved    -> logger.info { "$trainId: route reserved" }
 *             is RouteRequestResult.AllPathsBlocked -> logger.warn { "$trainId: all paths blocked" }
 *             is RouteRequestResult.Conflict   -> logger.warn { "$trainId: blocked by ${result.existingOwner} at ${result.blockName}" }
 *             is RouteRequestResult.NoRouteExists   -> logger.error { "$trainId: no topology route" }
 *             else -> logger.error { "$trainId: refused: $result" } // remaining subtypes
 *         }
 *     }
 * }
 * ```
 *
 * @see TrainActuatorPort
 * @see RouteRequestResult
 * @since Issue #542 (SP0.3 — Goal 10)
 */
interface NetworkActuatorPort {
	/**
	 * Request a route reservation from [fromEndpointName] to [toEndpointName] for train [trainName].
	 *
	 * The interlocking finds a topologically valid path between the two named endpoints
	 * and atomically reserves all blocks along it if they are free.  If multiple paths exist,
	 * the implementation chooses one (typically by shortest distance or first-found).
	 *
	 * Endpoints may be either **InOut** names (full end-to-end route) or **Semaphore** names
	 * (partial route from/to an intermediate signal).  Partial routes are required when a
	 * train needs to reach a specific semaphore rather than a network boundary (e.g. Trains
	 * #4 and #5 in the ShuntingLoop scenario).
	 *
	 * The call is **synchronous** — it returns only after the reservation attempt has
	 * completed (success or failure).
	 *
	 * ## Invalid input
	 *
	 * A blank [trainName] is a programmer error and throws [IllegalArgumentException]. A non-blank
	 * [trainName] the simulation does not know (neither approved nor queued) does **not** throw: the
	 * simulation-backed port returns [RouteRequestResult.UnknownTrain] (Issue #1459).
	 *
	 * A [fromEndpointName] or [toEndpointName] that does not match any InOut or Semaphore in the
	 * network does **not** throw: it returns [RouteRequestResult.UnresolvedEndpoint] naming the
	 * endpoint (Issue #973). It is not "no route", because no topology search ran.
	 *
	 * [RouteRequestResult.NoRouteExists] is returned when the topology was searched and no path
	 * connects the requested endpoints.  [RouteRequestResult.UnresolvedEndpoint] is returned when
	 * the kernel refused before pathfinding because it could not resolve an endpoint name — see
	 * that type's own KDoc.  [RouteRequestResult.Conflict] is returned when a
	 * path exists but a block along it is already owned by another train — it carries the
	 * conflicting block name and the owning train name so a dispatcher can wait for that
	 * specific train rather than retrying blindly.
	 *
	 * @param trainName        Identifier of the train that will use the reserved route.
	 *   Must be non-blank; matched against the train registry in the simulation.
	 * @param fromEndpointName Name of the entry InOut or Semaphore (must exist in the network).
	 * @param toEndpointName   Name of the exit InOut or Semaphore (must exist in the network).
	 * @return [RouteRequestResult] indicating outcome; never `null`.
	 * @throws IllegalArgumentException if [trainName] is blank.
	 */
	fun requestRoute(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String
	): RouteRequestResult = requestRoute(trainName, fromEndpointName, toEndpointName, null)

	/**
	 * [requestRoute] for a command planned on an earlier snapshot (Issue #1465, SP3.10): the one body every
	 * implementation provides; the three-argument form calls it with `null`.
	 *
	 * `null` [recheck] is today's behaviour, unchanged. With a [RouteRecheck], the simulation-backed port
	 * resolves the precondition's names (origin, sections, switches) and asks the kernel to re-check them
	 * against live state at the drain before anything is touched; a condition no longer met, or a name that
	 * resolves to nothing, answers [RouteRequestResult.PreconditionChanged] carrying N and D. Only the
	 * planned route is granted, never another one.
	 *
	 * @param recheck the precondition the command was planned on and the drain tick; `null` for none
	 */
	fun requestRoute(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String,
		recheck: RouteRecheck?
	): RouteRequestResult

	/**
	 * Release all track blocks -- and any signal still cleared on its behalf -- reserved for
	 * [trainName].
	 *
	 * The symmetric counterpart of [requestRoute]: when a train completes its journey or
	 * reverses, the dispatcher releases the route so the blocks return to the free pool.
	 * The operation is **idempotent** — calling it when [trainName] holds no reservation and no
	 * cleared signal is a no-op and returns `false`.  Blocks transition RESERVED → FREE.
	 *
	 * ## Truthful return value (Issue #893, task A7 -- binding traffic-simulation-expert R5 ruling)
	 *
	 * `true` covers every case where this call actually changed [trainName]'s registry/signal
	 * state, including a **signals-only** release: a train can hold a cleared signal with zero
	 * blocks reserved (e.g. after a partial release reclaimed its un-travelled tail), and that
	 * reset is just as real a state change as a block returning to FREE. `false` is reserved for
	 * the genuine no-op — [trainName] held neither a block nor a cleared signal — which callers
	 * may use to distinguish "nothing to release" from "released".
	 *
	 * Two guarantees callers may rely on:
	 *
	 * 1. **`false` is never a failure indicator, and no caller may retry on it.** It reports one
	 *    thing only: [trainName] had no block and no cleared signal to give back *at the moment
	 *    this method was called*. It never means "the release attempt failed" -- there is no
	 *    failure mode this method can report via its return value (see guarantee 2). A caller
	 *    that retries `releaseRoute` because it saw `false`, hoping a later call will succeed
	 *    where this one "failed", is retrying on a state that will not change on its own: if
	 *    nothing changes between calls, [trainName] still holds nothing and `false` recurs
	 *    forever. Treat `false` purely as **information** ("there was nothing here"), never as a
	 *    **command to retry**.
	 * 2. **`true` reports a registry/signal STATE CHANGE, not per-element success.** The
	 *    reference implementation ([cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.releasePathDetailed])
	 *    catches, logs, and swallows individual element failures internally -- a block whose
	 *    `cancelPathSetup` throws, or a switch whose `unlock` throws, is logged at WARN and
	 *    skipped, never surfaced to the caller. `releaseRoute` still reports `true` in that case,
	 *    because the registry/signal bookkeeping this train owned was still cleared (or attempted
	 *    to be cleared) as a whole -- the return value answers "did I have something to release
	 *    and did I act on it", not "did every underlying element operation individually succeed".
	 *
	 * @param trainName Name of the train whose route should be released (non-blank).
	 * @return `true` if at least one block or one cleared signal was released, or a block was
	 *   deferred (Issue #1050); `false` if the train held neither. Never a failure signal either way
	 *   -- see the two guarantees above. Because a deferred release also returns `true`, a caller
	 *   that must retry a partial release calls [releaseRouteDetailed] and reads
	 *   [RouteRelease.deferredBlockIds] instead.
	 * @throws IllegalArgumentException if [trainName] is blank.
	 */
	fun releaseRoute(trainName: String): Boolean

	/**
	 * [releaseRoute] that also reports a **deferred** (partial) release (Issue #1050). This is the
	 * complete statement of the kept-block semantics; [RouteRelease] and the dispatcher's
	 * `cancel_route` result refer back to it.
	 *
	 * ## Kept blocks
	 *
	 * The release goes through the approach lock (Issue #974). A block stays registered to the train,
	 * and is listed in [RouteRelease.deferredBlockIds], when
	 * - the train stands on it (it stays OCCUPIED);
	 * - a governing signal of the reserved, unoccupied block shows a proceed aspect, so a train may be
	 *   committed to it (it books the block a second after reading the aspect): the signal drops to
	 *   STOP, the block stays RESERVED; or
	 * - the booking window of such an earlier deferral is still open.
	 *
	 * Every other block and the train's switches are freed, provided the route can be cut right after
	 * the kept blocks; a switch next to a kept block stays locked until that block is released too.
	 *
	 * ## Retry
	 *
	 * A repeated call frees a kept block only after the train has left it or its booking window has
	 * closed: the next call finds the signal at STOP and frees the block, unless the train booked it
	 * meanwhile, in which case it is occupied and stays until the train has left it.
	 *
	 * ## Refused release
	 *
	 * A release is **refused** instead when the route cannot be cut even right after the blocks the
	 * train stands on (a switch or rear-facing signal there, Issue #1242): then no signal changes and
	 * nothing is freed, every block is listed as deferred, and a retry is refused the same way until
	 * the head reaches a block the route can be cut after.
	 * [RouteRelease.refused] carries its `RELEASE_REFUSED` denial (Issue #1258); a deferral never does.
	 *
	 * The default delegates to [releaseRoute] and reports nothing deferred.
	 *
	 * @throws IllegalArgumentException if [trainName] is blank.
	 * @since Issue #1050
	 */
	fun releaseRouteDetailed(trainName: String): RouteRelease = RouteRelease(releaseRoute(trainName), emptyList())

	/**
	 * Release route [routeId] (`R<n>`, as the snapshot's `routes` facet shows it) and every later route of the
	 * same train, as one unit (Issue #1469 PR-B, ruling R3.2; ADR part 2 §2.4 cancel chain). The kernel side is
	 * `PathReservationService.releaseRouteChain`.
	 *
	 * - The chain is freed whole, deferred whole (an approach lock or an open booking window on one of its
	 *   blocks: its signals go to STOP, newest route first, and a repeat after the window frees it), or refused
	 *   whole: [RouteRelease.refused] carries `RELEASE_REFUSED` when the train's route cannot be cut back to the
	 *   route's start, and then nothing changed.
	 * - The signals of the routes the train keeps are never touched.
	 * - [RouteRelease.chainRouteIds] lists the chain, the given route first.
	 * - [RouteRelease.routeState] is [ReleasedRouteState.UNKNOWN] for an id with no live route (malformed, never
	 *   issued, or freed) and [ReleasedRouteState.ENTERED] when a route of the chain is entered. Neither is a
	 *   denial here and neither changes anything: the applier, which knows the snapshot the command was made
	 *   from, decides what they mean (#1480, #1484).
	 *
	 * `NetworkCommandExecutor` calls it. The default throws, so a port that cannot release by id says so.
	 *
	 * @throws IllegalArgumentException if [routeId] is blank.
	 * @throws UnsupportedOperationException from the default implementation.
	 * @since Issue #1469
	 */
	fun releaseRouteById(routeId: String): RouteRelease =
		throw UnsupportedOperationException("releaseRouteById is not supported by this port")

	/**
	 * Renew route [routeId] (`R<n>`, as the snapshot's `routes` facet shows it) against the simulator's expiry
	 * (Issue #1589 row (a), owner ruling R33; ADR part 1b §1b.2, part 2 §2.3 `renew_route`). Carried out on the
	 * simulation thread at the drain.
	 *
	 * - The clocks are per train (rulings D1-D3 of #1220): a renewal of one live route restarts the expiry clocks
	 *   of the owner's WHOLE holding from now, through the context's `ExpiryClocks` seam of #1484: the
	 *   registration age (C1), the tail stall clock (C2), both also when another train's request triggers the
	 *   expiry (C3), and the orphan sweeper's holding clock (C4, C5), which reads the same seam.
	 * - While a hold is live on the owner its clocks stand still: the renewal is carried out and changes no clock
	 *   ([RouteRenewal.clocksRestarted] `false`).
	 * - The route record counts one more renewal and keeps the second it was set. Nothing else changes: no track
	 *   section, route id, signal, switch or approach-locked release. A renewal frees nothing and reserves nothing.
	 * - An id with no live route (malformed, never issued, freed, or released by an automatic) renews nothing and
	 *   changes no clock: [RouteRenewal.live] is `false`. It is not a denial here; the executor makes it
	 *   `PRECONDITION_CHANGED` at commit (the translator refused a dead id at N with `NO_ROUTE_HELD`).
	 *
	 * The default throws, so a port that cannot renew says so.
	 *
	 * @throws IllegalArgumentException if [routeId] is blank.
	 * @throws UnsupportedOperationException from the default implementation.
	 * @since Issue #1589
	 */
	fun renewRouteById(routeId: String): RouteRenewal =
		throw UnsupportedOperationException("renewRouteById is not supported by this port")

	/**
	 * The id (`R<n>`) of the newest live route of [train], or `null` when it holds none (Issue #1588): the route a
	 * `set_route` granted at this drain, which its outcome line names. Read on the simulation thread, right after
	 * the commit. The default knows no route ids.
	 */
	fun newestRouteIdOf(train: String): String? = null

	/**
	 * Register the dispatcher's by-train cancel of [trainName], which [releaseRouteDetailed] just deferred, so the
	 * kernel completes it by itself once the booking window has ended and no train is in approach (Issue #1664, the
	 * time release under approach locking). The completion keeps [author] (ADR row C7) and is no counted automatic.
	 *
	 * Only `NetworkCommandExecutor` calls it, after a deferred `ReleaseTrainRoutes` (an architecture test pins the
	 * single caller): the sweeper's and the expiry's deferrals keep their own retries. The default registers
	 * nothing.
	 *
	 * @since Issue #1664
	 */
	fun registerDeferredTrainCancel(
		trainName: String,
		author: ActionAuthor?
	) = Unit

	/**
	 * [registerDeferredTrainCancel] for a cancel by route id ([releaseRouteById]: `ReleaseRoute`, `EmergencyCancel`);
	 * a malformed or dead id registers nothing. The default registers nothing.
	 *
	 * @since Issue #1664
	 */
	fun registerDeferredRouteCancel(
		routeId: String,
		author: ActionAuthor?
	) = Unit

	/**
	 * Command a named rail switch to the given position.
	 *
	 * The switch is set only if it is not currently locked (i.e. no train is occupying
	 * or reserved through it).  If the switch is already in the requested position the
	 * call is a no-op and still returns `true`.
	 *
	 * @param switchName Name of the switch (must exist in the network; case-sensitive).
	 * @param position   Target position: [RailSwitch.Conf.MAIN] or [RailSwitch.Conf.BRANCH].
	 * @return `true` if the switch is now in [position]; `false` if it is locked, or if
	 *   no switch with that name exists.
	 */
	fun setSwitchPosition(
		switchName: String,
		position: RailSwitch.Conf
	): Boolean

	/**
	 * Command a named semaphore to display the given signal aspect.
	 *
	 * Both **upgrades** (e.g. STOP → FREE) and **downgrades** (e.g. FREE → S30) are
	 * permitted on a dynamic semaphore.  Downgrades are physically hard for a train to
	 * reach in time due to braking distance, but they are allowed at the command
	 * surface — the dispatcher/interlocking decides whether to issue one.
	 *
	 * A **constant** semaphore (predzvěst / narážník / rychlostnik — a fixed-aspect
	 * signal whose value must not change) ignores writes.  Requesting a *different*
	 * aspect on a constant semaphore returns `false` (constant semaphores must stay
	 * constant); requesting its current aspect returns `true` as an idempotent no-op.
	 *
	 * Calling this method with the currently-displayed aspect on a dynamic semaphore is
	 * likewise a no-op and returns `true`.
	 *
	 * This is the unattributed convenience form: the default implementation delegates to the
	 * attributed 3-arg overload with `trainName = null`, so an implementation only needs to
	 * override the 3-arg form. Override this 2-arg form only to break the delegation cycle if
	 * the 3-arg override itself delegates back here (see [setSignalAspect] below).
	 *
	 * @param semaphoreName Name of the semaphore (must exist in the network; case-sensitive).
	 * @param signal        Target signal aspect (e.g. [Signal.STOP], [Signal.FREE]).
	 * @return `true` if the semaphore now displays [signal]; `false` if no semaphore with
	 *   that name exists, or if the semaphore is constant and [signal] differs from its
	 *   fixed aspect.
	 */
	fun setSignalAspect(
		semaphoreName: String,
		signal: Signal
	): Boolean = setSignalAspect(semaphoreName, signal, trainName = null)

	/**
	 * Attributed [setSignalAspect]: identical write, but the caller supplies the [trainName]
	 * the write is made on behalf of, enabling G5 cleared-signal ownership tracking so that a
	 * later [releaseRoute] for [trainName] can reset this semaphore.
	 *
	 * This is the **abstract contract method** — every implementation must provide it so that
	 * attribution cannot be silently dropped (which would re-open the G5 hole of #898). A
	 * test fake that does not care about attribution may delegate to the 2-arg form, but it
	 * must then also override the 2-arg form to break the delegation cycle (the 2-arg default
	 * calls this 3-arg form; a 3-arg override that calls the 2-arg default would recurse).
	 *
	 * @param semaphoreName Name of the semaphore (must exist in the network; case-sensitive).
	 * @param signal        Target signal aspect.
	 * @param trainName     The train this write is made on behalf of, or `null` for an
	 *   unattributed write (equivalent to the 2-arg overload).
	 * @return `true` if the semaphore now displays [signal]; `false` if no semaphore with
	 *   that name exists, or if the semaphore is constant and [signal] differs from its
	 *   fixed aspect.
	 * @since Issue #898 (follow-up to #893 task A6 — G5 attribution slice)
	 */
	fun setSignalAspect(
		semaphoreName: String,
		signal: Signal,
		trainName: String?
	): Boolean
}

/**
 * Result of a [NetworkActuatorPort.releaseRouteDetailed] call.
 *
 * @property anyReleased same meaning as the [NetworkActuatorPort.releaseRoute] return value
 * @property deferredBlockIds stable ids of blocks kept reserved; non-empty means the release is
 *   not complete: a refused release (Issue #1242) lists the whole route, an approach-lock deferral
 *   or a partial release lists the blocks it kept (see [NetworkActuatorPort.releaseRouteDetailed])
 * @property changedState whether the call changed railway state -- freed a block or set a signal to STOP
 *   (`PathRelease.changedState`, Issue #1476) -- unlike [anyReleased], which also reports a refused
 *   release that changed nothing. The counted automatics read it; it defaults to [anyReleased] for a
 *   port that cannot tell.
 * @property refused the typed denial when the release was refused (`RELEASE_REFUSED`, WAIT, Issue #1258): its
 *   `conflictAt` names the switch or rear-facing signal the route cannot be cut at. `null` for a release that
 *   freed something or deferred part of the route -- a deferred release is a partial act, not a denial
 *   (#1463 Q4) -- and for a port that cannot tell (the interface default).
 * @property chainRouteIds the routes a [NetworkActuatorPort.releaseRouteById] call acted on, the given route
 *   first (Issue #1469); empty for a release by train and for an unknown route
 * @property routeState whether the route of a [NetworkActuatorPort.releaseRouteById] call was live, unknown or
 *   entered (Issue #1469); [ReleasedRouteState.LIVE] for a release by train
 * @since Issue #1050
 */
data class RouteRelease(
	val anyReleased: Boolean,
	val deferredBlockIds: List<String>,
	val changedState: Boolean = anyReleased,
	val refused: Denial? = null,
	val chainRouteIds: List<String> = emptyList(),
	val routeState: ReleasedRouteState = ReleasedRouteState.LIVE
) {
	/**
	 * `true` when part of the route was kept back; see [NetworkActuatorPort.releaseRouteDetailed]
	 * for which blocks are kept and when a repeated call frees them.
	 */
	val deferred: Boolean get() = deferredBlockIds.isNotEmpty()
}

/**
 * Result of a [NetworkActuatorPort.renewRouteById] call (Issue #1589).
 *
 * @property routeId the route id the call was given, as given
 * @property trainId the owner of the renewed route; `null` when no live route had that id, and nothing changed
 * @property renewals the route's renewal count after this renewal; 0 when nothing was renewed
 * @property clocksRestarted whether the owner's expiry clocks restarted; `false` for a held owner, whose clocks
 *   stand still, and when nothing was renewed
 * @since Issue #1589
 */
data class RouteRenewal(
	val routeId: String,
	val trainId: String? = null,
	val renewals: Int = 0,
	val clocksRestarted: Boolean = false
) {
	/** `true` when a live route had the id and was renewed. */
	val live: Boolean get() = trainId != null
}

/**
 * What a [NetworkActuatorPort.releaseRouteById] call found for its route id (Issue #1469, ruling R3.2). Only
 * [LIVE] can change state; [UNKNOWN] and [ENTERED] are not denials at the port.
 *
 * @since Issue #1469
 */
enum class ReleasedRouteState {
	/** The route was live and not entered: the release ran (freed, deferred or refused). */
	LIVE,

	/** No live route has that id (malformed, never issued, or freed): nothing changed. */
	UNKNOWN,

	/** A route of the chain is entered: nothing changed. */
	ENTERED
}

/**
 * Result of a [NetworkActuatorPort.requestRoute] call.
 *
 * The sealed hierarchy lets dispatcher implementations (including LLM-based ones) react
 * to each outcome without inspecting numeric codes or string messages.
 *
 * ## Typed denials (Issue #1464)
 *
 * Every refusal extends the sealed [Denied] and carries a typed [Denied.denial] (#1463), so
 * `(result as? RouteRequestResult.Denied)?.denial` reads any refusal, today's and later ones, while an
 * exhaustive `when` over the leaf subtypes still forces every consumer to decide. The simulation-backed
 * port fills the denial from the kernel result (`toRouteRequestResult`, one exhaustive mapping); a
 * refusal built by hand (a test double) gets a denial built from its own fields. Each leaf accepts only
 * its own [DenialCode].
 *
 * @since Issue #542 (SP0.3 — Goal 10)
 */
sealed class RouteRequestResult {
	/**
	 * A refusal: nothing was reserved. [denial] carries the code, its class and stage, the verbatim
	 * prose ([Denial.detail], which is what a dispatcher shows today) and the facts to recover from.
	 *
	 * @since Issue #1464
	 */
	sealed class Denied : RouteRequestResult() {
		/** The typed denial of this refusal. */
		abstract val denial: Denial

		/** Checks that [denial] carries [code], the one code of this subtype. */
		protected fun requireCode(code: DenialCode) {
			require(denial.code == code) {
				"${this::class.simpleName} carries denial code $code, not ${denial.code}"
			}
		}
	}

	/**
	 * The route was found and all blocks along it were atomically reserved for [trainName].
	 *
	 * @property trainName   The train for which the route was reserved.
	 * @property blocksCount Number of track blocks that were reserved.
	 */
	data class Reserved(
		val trainName: String,
		val blocksCount: Int
	) : RouteRequestResult()

	/**
	 * No route was established between the requested endpoints, and retrying the identical
	 * request will always yield the same result.  The dispatcher should log this as an error.
	 *
	 * Means only one thing: **the topology was searched and holds no path** — the endpoints are
	 * as requested, but there is no switch-legal route between them: the topology graph
	 * has none, or only switch-blind or reversal-only ones (e.g. Praha S2 -> S11).  Maps from
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.NoPathExists].
	 * A refusal that never reached pathfinding because an endpoint name did not resolve is
	 * [UnresolvedEndpoint], not this result (Issue #973).
	 *
	 * An over-budget search is [RouteSearchInconclusive], not this result (Issue #1464).
	 *
	 * @property fromEndpointName The requested entry point name.
	 * @property toEndpointName   The requested exit point name.
	 * @property denial `NO_ROUTE_EXISTS`; `alternatives` are the separators facing the train from a
	 *   semaphore origin (Issue #1402); empty for an InOut origin.
	 */
	data class NoRouteExists(
		val fromEndpointName: String,
		val toEndpointName: String,
		override val denial: Denial =
			Denial.Plain(DenialCode.NO_ROUTE_EXISTS, "No path exists: $fromEndpointName → $toEndpointName")
	) : Denied() {
		init {
			requireCode(DenialCode.NO_ROUTE_EXISTS)
		}
	}

	/**
	 * The route search between the requested endpoints stopped at its node budget, so there is no
	 * answer about the pair: neither "no path" nor "blocked". Maps from
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.RouteSearchInconclusive].
	 *
	 * Permanent for the identical request, like [NoRouteExists]: the answer is cached per pair and the
	 * topology never changes. The way out is a shorter hop, which [Denial.alternatives] lists (the
	 * signals facing the train from a semaphore origin). No shipped network reaches the budget.
	 *
	 * @property fromEndpointName The requested entry point name.
	 * @property toEndpointName   The requested exit point name.
	 * @property denial `ROUTE_SEARCH_INCONCLUSIVE`
	 * @since Issue #1464
	 */
	data class RouteSearchInconclusive(
		val fromEndpointName: String,
		val toEndpointName: String,
		override val denial: Denial
	) : Denied() {
		init {
			requireCode(DenialCode.ROUTE_SEARCH_INCONCLUSIVE)
		}
	}

	/**
	 * The kernel refused before pathfinding because it could not resolve [endpointName] to an
	 * InOut or Semaphore of this network: no topology search ran, so no candidate-path count and
	 * no owning train exist to report.  Maps from
	 * an endpoint lookup that found nothing.
	 *
	 * Permanent, like [NoRouteExists]: retrying the identical request always fails until the
	 * caller names an endpoint that exists.  Unlike [NoRouteExists], it names the endpoint to
	 * correct rather than claiming the topology holds no path.
	 *
	 * Produced by the one body of [DefaultNetworkActuatorPort.requestRoute] (Issue #1459).
	 *
	 * @property endpointName The requested endpoint name that did not resolve, verbatim.
	 * @property denial `UNRESOLVED_ENDPOINT`, `conflictAt` = the endpoint
	 * @since Issue #973
	 */
	data class UnresolvedEndpoint(
		val endpointName: String,
		override val denial: Denial =
			Denial.Plain(
				DenialCode.UNRESOLVED_ENDPOINT,
				"Unknown route endpoint: $endpointName",
				conflictAt = ConflictElement(ConflictKind.ENDPOINT, endpointName)
			)
	) : Denied() {
		init {
			requireCode(DenialCode.UNRESOLVED_ENDPOINT)
		}
	}

	/**
	 * A topological path exists but all candidate paths are currently blocked
	 * (OCCUPIED or RESERVED by other trains).
	 *
	 * The dispatcher may retry after waiting for a block to become free.
	 *
	 * @property attemptedPaths Number of topological candidate paths that were checked
	 *   (always `≥ 0`).
	 * @property denial `ALL_PATHS_BLOCKED`, a [Denial.Contention] naming what held each candidate:
	 *   blocks and switch claims, the blocking trains and the first blocker. This hand-built default
	 *   detail deliberately carries the shorter attempts-only form: the endpoint-named rendering
	 *   ("A → B, attempts: …") is the log/denial face the port's `ReservationResultMapping` builds --
	 *   the two shapes are deliberate, not drift, and the prose strings are byte-identical-constrained
	 */
	data class AllPathsBlocked(
		val attemptedPaths: Int,
		override val denial: Denial =
			Denial.Contention(DenialCode.ALL_PATHS_BLOCKED, "All paths blocked (attempts: $attemptedPaths)")
	) : Denied() {
		init {
			requireCode(DenialCode.ALL_PATHS_BLOCKED)
		}
	}

	/**
	 * A topological path exists but could not be reserved because a block along it is
	 * already owned by another train.
	 *
	 * Unlike [AllPathsBlocked] (no candidate path was reservable right now) and
	 * [NoRouteExists] (no topology path at all), this result identifies *who* is
	 * blocking, so a dispatcher can wait for that specific train rather than retrying
	 * blindly.  Maps from
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.Conflict].
	 *
	 * Only string identifiers are carried (no live domain object) to honour this port's
	 * "no live domain objects leaked to callers" contract.
	 *
	 * @property blockName     Name of the conflicting block, or `null` if the block is
	 *   unnamed.
	 * @property existingOwner Name of the train that already owns the conflicting block.
	 * @property denial `CONFLICT`, `conflictAt` = the block (its stable block id when built by the port),
	 *   `blockedBy` = [existingOwner]
	 */
	data class Conflict(
		val blockName: String?,
		val existingOwner: String,
		override val denial: Denial =
			Denial.Contention(
				DenialCode.CONFLICT,
				"Block ${blockName ?: "?"} occupied by train $existingOwner",
				blockedBy = listOf(existingOwner),
				conflictAt = ConflictElement(ConflictKind.BLOCK, blockName, holder = existingOwner)
			)
	) : Denied() {
		init {
			requireCode(DenialCode.CONFLICT)
		}
	}

	/**
	 * The requested origin is not contiguous with the train's current position: it bounds none
	 * of the blocks the train holds or occupies, so the train could never reach the route.
	 *
	 * Maps from
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.NonContiguousStart].
	 *
	 * Distinct from [AllPathsBlocked] on purpose. `AllPathsBlocked` says "not right now, try
	 * later"; this says "not from there, ever" — retrying the identical request while the train
	 * stays put will always fail, and counting it as contention would hide a dispatcher-output
	 * defect inside a routine-traffic metric (Issue #893).
	 *
	 * ## One mapping (task A-R1b)
	 *
	 * [DefaultNetworkActuatorPort] maps the kernel's `NonContiguousStart` through the one mapping
	 * `toRouteRequestResult` (Issues #968, #1464). Since Issue #1459 the port has one body, so one kernel
	 * outcome always yields one [RouteRequestResult] (invariant I4).
	 *
	 * @property fromEndpointName The rejected origin name, as requested.
	 * @property reason English explanation naming the origin and the legal origins for this
	 *   train, suitable for dispatcher display and for feeding back to an LLM dispatcher.
	 * @property denial `ORIGIN_NOT_CONTIGUOUS`, `alternatives` = the legal origins (sorted)
	 * @since Issue #893 (phase alpha, task A-R1)
	 */
	data class OriginNotContiguous(
		val fromEndpointName: String,
		val reason: String,
		override val denial: Denial = Denial.Plain(DenialCode.ORIGIN_NOT_CONTIGUOUS, reason)
	) : Denied() {
		init {
			requireCode(DenialCode.ORIGIN_NOT_CONTIGUOUS)
		}
	}

	/**
	 * The request was **permanently** impossible, not merely busy; the impossibility classes are
	 * listed on
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.GeometricallyImpossible],
	 * which this maps from.
	 *
	 * Distinct from [AllPathsBlocked] on purpose, exactly as [OriginNotContiguous] is: retrying
	 * the identical request while the network topology and signal facings stay as they are will
	 * always fail, and counting it as contention would hide a dispatcher-output defect inside a
	 * routine-traffic metric (Issue #903, same reasoning as Issue #893).
	 *
	 * ## One mapping
	 *
	 * [DefaultNetworkActuatorPort] maps the kernel's `GeometricallyImpossible` through the one mapping
	 * `toRouteRequestResult` (Issues #968, #1464); its one body (Issue #1459) yields one
	 * [RouteRequestResult] for one kernel outcome (invariant I4, same as [OriginNotContiguous]).
	 *
	 * @property reason English explanation of which permanent-impossibility class fired.
	 * @property denial `GEOMETRICALLY_IMPOSSIBLE`, a [Denial.Geometric] with its
	 *   [cz.vutbr.fit.interlockSim.ports.denial.GeometricReason]; a hand-built result leaves the reason
	 *   unclassified (`null`)
	 * @since Issue #903
	 */
	data class GeometricallyImpossible(
		val reason: String,
		override val denial: Denial =
			Denial.Geometric(
				DenialCode.GEOMETRICALLY_IMPOSSIBLE,
				reason,
				reason = null,
				candidateIndex = null,
				count = 1
			)
	) : Denied() {
		init {
			requireCode(DenialCode.GEOMETRICALLY_IMPOSSIBLE)
		}
	}

	/**
	 * Every candidate route was refused because it either does not continue the route the train
	 * already holds or is geometrically impossible, and at least one candidate diverged. The stored
	 * route ends at [heldTarget], while a divergent candidate would start elsewhere (for example a
	 * train standing at `zA`, holding a route to `doA2`, asked for one that diverges at switch `vA`). Maps from
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.DivergesFromHeldRoute].
	 *
	 * Distinct from [AllPathsBlocked] on purpose: no block was busy, so "retry in a later tick"
	 * is wrong advice. The identical request fails until the train's held route is extended from
	 * [heldTarget], completed or cancelled (`cancel_route`). Nothing was reserved, thrown or
	 * cleared (Issue #1066).
	 *
	 * @property heldTarget Name of the stored route's target separator.
	 * @property reason English explanation of the divergence.
	 * @property denial `DIVERGES_FROM_HELD_ROUTE`, `conflictAt` = the held route's end, `alternatives` =
	 *   [heldTarget]
	 * @since Issue #1066
	 */
	data class DivergesFromHeldRoute(
		val heldTarget: String,
		val reason: String,
		override val denial: Denial =
			Denial.Plain(
				DenialCode.DIVERGES_FROM_HELD_ROUTE,
				reason,
				conflictAt = ConflictElement(ConflictKind.ROUTE_END, heldTarget),
				alternatives = listOf(heldTarget)
			)
	) : Denied() {
		init {
			requireCode(DenialCode.DIVERGES_FROM_HELD_ROUTE)
		}
	}

	/**
	 * The request named a train the simulation does not know: it is neither approved (active) nor
	 * queued in the main process. Nothing was searched or reserved, so no route can get a phantom owner
	 * (Issue #1459, command-model ADR part 1b open point O2, owner ruling O6).
	 *
	 * A result, not an exception: an [IllegalArgumentException] out of `requestRoute` is caught by the
	 * synchronous `applyDecision` and the decision is dropped without a trace. Permanent for this
	 * request, like [UnresolvedEndpoint]. The check runs only when the main process lists its trains;
	 * without a main process, or with one that has no train list, it is skipped.
	 *
	 * @property trainName The requested train name, verbatim.
	 * @property denial `UNRESOLVED_TRAIN` (Issue #1464), the commit twin of the pre-check `UNKNOWN_TRAIN`
	 * @since Issue #1459
	 */
	data class UnknownTrain(
		val trainName: String,
		override val denial: Denial =
			Denial.Plain(
				DenialCode.UNRESOLVED_TRAIN,
				"Unknown train '$trainName': neither approved nor queued, nothing reserved"
			)
	) : Denied() {
		init {
			requireCode(DenialCode.UNRESOLVED_TRAIN)
		}
	}

	/**
	 * A route command planned on snapshot [snapshotTick] whose precondition no longer holds at drain
	 * [drainTick] (Issue #1465, SP3.10): the route origin, a section, a switch or the route itself
	 * changed between N and D. Nothing was reserved, locked, cleared or merged. Class `REPLAN`: the
	 * identical command carrying the same N fails until the planner re-plans on a fresh snapshot.
	 *
	 * Produced only by [NetworkActuatorPort.requestRoute] with a [RouteRecheck]; a request without one
	 * never gets it.
	 *
	 * @property trainName The requesting train.
	 * @property fromEndpointName The requested origin name.
	 * @property toEndpointName The requested target name.
	 * @property snapshotTick N, the tick the command was planned on.
	 * @property drainTick D, the tick of the drain.
	 * @property denial `PRECONDITION_CHANGED`, a [Denial.PreconditionChanged] with the same N and D and the
	 *   changed element as `conflictAt`. No default: there is no field to derive the element from.
	 * @since Issue #1465
	 */
	data class PreconditionChanged(
		val trainName: String,
		val fromEndpointName: String,
		val toEndpointName: String,
		val snapshotTick: Long,
		val drainTick: Long,
		override val denial: Denial
	) : Denied() {
		init {
			requireCode(DenialCode.PRECONDITION_CHANGED)
			val typed = denial as? Denial.PreconditionChanged
			require(typed != null) { "PreconditionChanged carries a Denial.PreconditionChanged, not $denial" }
			require(typed.n == snapshotTick && typed.d == drainTick) {
				"The denial's ticks (n=${typed.n}, d=${typed.d}) differ from the result's ($snapshotTick, $drainTick)"
			}
		}
	}
}
