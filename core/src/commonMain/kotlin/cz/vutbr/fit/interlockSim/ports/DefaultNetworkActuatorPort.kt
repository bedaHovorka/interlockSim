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
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryClocks
import cz.vutbr.fit.interlockSim.context.navigation.HeldSignalMarks
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.RouteChainState
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.sim.ApprovesTrains
import cz.vutbr.fit.interlockSim.sim.ProvidesDispatchLoopObservation
import cz.vutbr.fit.interlockSim.sim.resolveEndpoint
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.cellsByName
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import cz.vutbr.fit.interlockSim.util.switchesByStableName
import cz.vutbr.fit.interlockSim.xml.GeneratedElementName
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Simulation-backed implementation of [NetworkActuatorPort].
 *
 * Translates string-based dispatcher commands into actual simulation operations via
 * [SimulationEnvironment] and [PathReservationService].  This is the **act** side of the
 * agent's sense → decide → act loop, symmetric to [DefaultNetworkPerceptionPort] on the
 * sense side.
 *
 * ## Design
 *
 * Network elements (InOuts, semaphores, switches) are indexed by name at construction
 * time.  This makes per-call lookups O(1) and mirrors the approach in
 * [DefaultNetworkPerceptionPort].  All cached objects are stable for the lifetime of a
 * simulation context; no element is added or removed at runtime.
 *
 * The `requestRoute` method has one body, `reserveByEndpoints` (Issue #1459, SP3.1 #1456 Q1; the
 * four-argument member since Issue #1465): it
 * checks the train name, resolves both endpoint names with this port's own index
 * ([resolveEndpoint] over the InOut and semaphore caches, InOut first) and calls
 * [PathReservationService.reservePath] with the located separators. Every caller -- the
 * dispatcher-agent stack, [cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher] and
 * `:fast-sim` -- runs that same code from the name to the kernel.  `releaseRouteDetailed` maps to [PathReservationService.releasePathDetailed], and
 * `releaseRoute` reduces its result to a Boolean.  Switch and
 * signal commands mutate the respective dynamic wrapper's property directly (same pattern
 * used by the interlocking and dispatcher logic in [ShuntingLoop]).
 *
 * ## String-based identifiers
 *
 * All methods identify elements by their string names (same as [NetworkActuatorPort]
 * contract).  Unknown names produce well-defined failure responses as documented on each
 * method — no live domain objects are ever leaked to callers.
 *
 * ## Thread-safety
 *
 * Not thread-safe.  All calls must originate from the single kDisco simulation thread
 * (SP3.1 #1456 Q9): at the control-step drain, inside a kDisco process, or in teardown. Its
 * production callers of [requestRoute] are the three appliers `DispatchDecisionApplier`
 * (`:dispatcher-agent`), `applyDecision` (`SynchronousDispatcherWiring`) and
 * `applyToolDrivenToActuator` (`ToolDrivenDecisions`), each at the drain; `TargetSelectionSingleEntryTest`
 * pins that set. The routing thread and the dispatcher thread never call this port: they post
 * commands.
 *
 * @param env The simulation environment providing element lookups and routing services.
 * @param pathReservationService Path reservation service (defaults to
 *   `env.getRoutingServices().getPathReservationService()`); injectable for testing.
 *
 * @see NetworkActuatorPort
 * @see DefaultNetworkPerceptionPort
 * @since Issue #545 (SP0.6 — Goal 10)
 */
class DefaultNetworkActuatorPort(
	private val env: SimulationEnvironment,
	private val pathReservationService: PathReservationService =
		env.getRoutingServices().getPathReservationService()
) : NetworkActuatorPort {
	/**
	 * The held-signal marks of the reservation service's ledger (Issue #1484); `null` for a service that keeps none
	 * (a test double), which then gates nothing.
	 */
	private val heldSignalMarks: HeldSignalMarks? = pathReservationService as? HeldSignalMarks

	/** The context's expiry clocks (Issue #1484), which a renewal restarts (Issue #1589); read on first renewal. */
	private val expiryClocks: ExpiryClocks by lazy { env.getRoutingServices().getExpiryClocks() }

	// ── Caches built once at construction ─────────────────────────────────

	/** All InOut wrappers indexed by their name for O(1) lookup. */
	private val inOutByName: Map<String, DynamicInOut> =
		env.getInOuts().associateBy { it.name }

	/** All semaphore cells indexed by name for O(1) lookup. */
	private val semaphoreByName: Map<String, DynamicRailSemaphore> =
		buildSemaphoreCache()

	/** All rail-switch cells indexed by name for O(1) lookup. */
	private val switchByName: Map<String, DynamicRailSwitch> =
		buildSwitchCache()

	// ── NetworkActuatorPort ───────────────────────────────────────────────

	/** Resolves a [RouteRecheck]'s names; its sectionId index is built on the first recheck only (Issue #1465). */
	private val preconditionResolver by lazy { RoutePreconditionResolver(env, switchByName) }

	/** The one body of both `requestRoute` forms: `null` [recheck] is today's request (Issue #1465). */
	override fun requestRoute(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String,
		recheck: RouteRecheck?
	): RouteRequestResult {
		require(trainName.isNotBlank()) { "trainName must be non-blank" }
		return reserveByEndpoints(trainName, fromEndpointName, toEndpointName, recheck)
	}

	/**
	 * The one body of [requestRoute] (Issue #1459, SP3.1 #1456 Q1). In order:
	 *
	 * 1. **Train check** (ADR part 1b open point O2, owner ruling O6): a train the main process does
	 *    not know, approved or queued, gets [RouteRequestResult.UnknownTrain] and nothing is
	 *    reserved, so no route can get a phantom owner. It is a result, never a `require`: the
	 *    synchronous `applyDecision` drops an [IllegalArgumentException] silently. See
	 *    [isKnownTrain] for when the check is skipped.
	 * 2. **Endpoints:** both names are resolved with this port's index ([resolveEndpoint], InOut
	 *    first); a name that resolves to nothing is [RouteRequestResult.UnresolvedEndpoint] (Issue
	 *    #973) and the kernel is not asked.
	 * 3. **Kernel:** with no [recheck], [PathReservationService.reservePath], exactly today's call. With one
	 *    (Issue #1465), its names are resolved first ([RoutePreconditionResolver]; a name that fails is a
	 *    fail-closed [RouteRequestResult.PreconditionChanged] and the kernel is not asked), then
	 *    [PathReservationService.reservePlannedPath].
	 * 4. The one exhaustive mapping `toRouteRequestResult` (Issues #968, #1464), which attaches the typed
	 *    denial.
	 */
	private fun reserveByEndpoints(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String,
		recheck: RouteRecheck?
	): RouteRequestResult {
		if (isKnownTrain(trainName) == false) {
			logger.warn {
				"requestRoute: unknown train '$trainName' ($fromEndpointName → $toEndpointName): " +
					"neither approved nor queued, nothing reserved"
			}
			return RouteRequestResult.UnknownTrain(trainName)
		}
		val from =
			resolveEndpoint(fromEndpointName, inOutByName, semaphoreByName)
				?: return unresolvedEndpointResult(trainName, fromEndpointName, toEndpointName, fromEndpointName)
		val to =
			resolveEndpoint(toEndpointName, inOutByName, semaphoreByName)
				?: return unresolvedEndpointResult(trainName, fromEndpointName, toEndpointName, toEndpointName)
		if (recheck == null) {
			return pathReservationService
				.reservePath(trainName, from, to)
				.toRouteRequestResult(trainName, fromEndpointName, toEndpointName)
		}
		return when (val resolution = preconditionResolver.resolve(trainName, fromEndpointName, toEndpointName, recheck)) {
			is PreconditionResolution.Refused -> resolution.result
			is PreconditionResolution.Resolved ->
				pathReservationService
					.reservePlannedPath(trainName, from, to, resolution.planned)
					.toRouteRequestResult(trainName, fromEndpointName, toEndpointName)
		}
	}

	/**
	 * Whether the main process knows [trainName] as approved ([ApprovesTrains.getApprovedTrains])
	 * or queued ([ProvidesDispatchLoopObservation.latestDispatchLoopSnapshot], the interface lookup
	 * `MainProcessDispatchLoopSensorPort` uses, so this port names no loop class); `null` when there
	 * is nothing to check against:
	 * [env] is not a [DefaultSimulationContext], it has no main process yet, or the main process
	 * keeps neither list. A `null` skips the check, per the Issue #1459 owner ruling; note the
	 * intended difference from `RequestRouteTool.knownTrainIds`, which refuses to validate against
	 * a single missing-source list. No production main process with exactly one list reaches
	 * these appliers.
	 *
	 * The queued list is the one the loop published at the start of its current iteration, the
	 * list every dispatcher decides from; a train it approved since then is in the approved list.
	 * The synchronous rule-based wiring decides against the live queue at its drain step, one step
	 * ahead of that snapshot: a train queued inside the gap gets [RouteRequestResult.UnknownTrain]
	 * for that tick and is retried next tick (fail-closed, nothing reserved).
	 */
	private fun isKnownTrain(trainName: String): Boolean? {
		val mainProcess = (env as? DefaultSimulationContext)?.mainProcess ?: return null
		val approved = (mainProcess as? ApprovesTrains)?.getApprovedTrains()
		val queued = (mainProcess as? ProvidesDispatchLoopObservation)?.latestDispatchLoopSnapshot()?.queuedTrains
		if (approved == null && queued == null) return null
		return approved.orEmpty().any { it.name == trainName } || queued.orEmpty().any { it.trainId == trainName }
	}

	override fun releaseRoute(trainName: String): Boolean = releaseRouteDetailed(trainName).anyReleased

	override fun releaseRouteDetailed(trainName: String): RouteRelease {
		require(trainName.isNotBlank()) { "trainName must be non-blank" }
		// Issue #893 task A7: read BEFORE releasePath, which purges this bookkeeping as a side
		// effect of resetting the signals it recorded -- see PathReservationService.hasClearedSignals.
		val hadClearedSignals = pathReservationService.hasClearedSignals(trainName)
		val release = pathReservationService.releasePathDetailed(trainName)
		// Truthful per the traffic-simulation-expert R5 ruling: "the train's route state is now
		// clear" is true whenever EITHER blocks or signals were actually released. Before this fix,
		// a train holding cleared signals but zero blocks (reachable after a partial release
		// reclaimed its un-travelled tail, tasks A3/A4) had its signals genuinely reset here while
		// this method reported `false` -- OrphanReservationSweeper then never counted the reclaim
		// and, worse, treated the still-visible holding as unresolved on every subsequent sweep.
		// Deliberately NOT forced to `true` when NEITHER blocks nor signals existed: that case is
		// "trainName held no reservation at all", which DispatchDecisionApplier surfaces to the LLM
		// dispatcher as a distinct NO_RESERVATION outcome (AppliedOutcomeChannel) -- collapsing it
		// into the same `true` as a genuine release would erase that diagnostic signal for no gain,
		// since OrphanReservationSweeper never calls this method for a train with zero footprint.
		// A deferred block keeps its reservation; its signal was reset, so the state did change --
		// except when the release was refused because the PathInfo cannot be trimmed past the
		// blocks the train stands on (Issue #1242): then nothing changed, and `true` still reports
		// the deferral, as before; a repeat is refused the same way until the head has moved on.
		return RouteRelease(
			anyReleased = release.released.isNotEmpty() || release.deferred.isNotEmpty() || hadClearedSignals,
			deferredBlockIds = release.deferred.map { BlockIdentity.stableBlockId(it) },
			// Issue #1476: what the release really changed, for the counted automatics; the refusal above
			// reports `anyReleased` and changes nothing.
			changedState = release.changedState,
			// Issue #1258: only the refusal is a denial; a deferral or a partial release is a partial act.
			refused = if (release.refused) releaseRefusedDenial(trainName, release.refusedAt) else null
		)
	}

	/**
	 * See [NetworkActuatorPort.releaseRouteById]; the kernel side is
	 * [PathReservationService.releaseRouteChain] (Issue #1469 PR-B, ruling R3.2). A malformed id is
	 * [ReleasedRouteState.UNKNOWN] without reaching the kernel.
	 */
	override fun releaseRouteById(routeId: String): RouteRelease {
		require(routeId.isNotBlank()) { "routeId must be non-blank" }
		val seq = RouteIds.parse(routeId) ?: return RouteRelease(false, emptyList(), routeState = ReleasedRouteState.UNKNOWN)
		val chain = pathReservationService.releaseRouteChain(seq)
		val chainRouteIds = chain.chainIds.map(RouteIds::format)
		return when (chain.state) {
			RouteChainState.UNKNOWN_ROUTE ->
				RouteRelease(false, emptyList(), chainRouteIds = chainRouteIds, routeState = ReleasedRouteState.UNKNOWN)
			RouteChainState.ENTERED ->
				RouteRelease(false, emptyList(), chainRouteIds = chainRouteIds, routeState = ReleasedRouteState.ENTERED)
			RouteChainState.LIVE -> {
				val release = chain.release
				RouteRelease(
					anyReleased = release.released.isNotEmpty() || release.deferred.isNotEmpty() || release.signalsReset > 0,
					deferredBlockIds = release.deferred.map { BlockIdentity.stableBlockId(it) },
					changedState = release.changedState,
					// Only the refusal is a denial; a deferral is a partial act (#1463 Q4).
					refused = if (release.refused) routeReleaseRefusedDenial(routeId, chain) else null,
					chainRouteIds = chainRouteIds,
					routeState = ReleasedRouteState.LIVE
				)
			}
		}
	}

	/** See [NetworkActuatorPort.newestRouteIdOf]: the registry's live routes; a non-context environment has none. */
	override fun newestRouteIdOf(train: String): String? {
		val context = env as? SimulationContext ?: return null
		return context.scope
			.get<PathReservationRegistry>()
			.heldRoutes()
			.filter { it.trainId == train }
			.maxOfOrNull { it.id }
			?.let(RouteIds::format)
	}

	/** See [NetworkActuatorPort.registerDeferredTrainCancel]; the kernel side is the service's deferred-cancel table. */
	override fun registerDeferredTrainCancel(
		trainName: String,
		author: ActionAuthor?
	) {
		pathReservationService.rememberDeferredTrainCancel(trainName, author)
	}

	/** See [NetworkActuatorPort.registerDeferredRouteCancel]; a malformed id registers nothing. */
	override fun registerDeferredRouteCancel(
		routeId: String,
		author: ActionAuthor?
	) {
		val seq = RouteIds.parse(routeId) ?: return
		pathReservationService.rememberDeferredRouteCancel(seq, author)
	}

	/**
	 * See [NetworkActuatorPort.renewRouteById]: the kernel counts the renewal on the route record
	 * ([PathReservationService.renewRoute]), and the owner's clocks restart from now through the context's
	 * [ExpiryClocks] unless a hold has them stopped. A malformed id renews nothing without reaching the kernel.
	 * The floor writes both clocks at once; the [TailStallTracker] tail clock applies it lazily, at the next
	 * expiry evaluation after the renewal (the seam restarts a pre-floor snapshot when it judges it), so the
	 * tail expiry can land one evaluation step late.
	 */
	override fun renewRouteById(routeId: String): RouteRenewal {
		require(routeId.isNotBlank()) { "routeId must be non-blank" }
		val seq = RouteIds.parse(routeId) ?: return RouteRenewal(routeId)
		val route = pathReservationService.renewRoute(seq) ?: return RouteRenewal(routeId)
		val owner = route.trainId
		val restart = !expiryClocks.isFrozen(owner)
		if (restart) expiryClocks.restart(owner, currentSimulationTime())
		logger.debug {
			"renewRouteById: route $routeId of '$owner' renewed (${route.renewals} renewals); " +
				if (restart) "its clocks restarted" else "it is held, no clock restarted"
		}
		return RouteRenewal(routeId, owner, route.renewals, restart)
	}

	override fun setSwitchPosition(
		switchName: String,
		position: RailSwitch.Conf
	): Boolean {
		val sw =
			switchByName[switchName] ?: run {
				logger.debug { "setSwitchPosition: unknown switch '$switchName'" }
				return false
			}
		if (sw.conf == position) return true
		if (sw.locked) {
			// Switch is locked by a route reservation — cannot be moved while a path is active.
			logger.debug { "setSwitchPosition: switch '$switchName' is locked by route reservation" }
			return false
		}
		return try {
			sw.changeConf()
			sw.conf == position
		} catch (e: IllegalStateException) {
			logger.warn { "setSwitchPosition: cannot change '$switchName': ${e.message}" }
			false
		}
	}

	/**
	 * Attributed overload of [setSignalAspect]: identical write, but the caller supplies the
	 * [trainName] the write is made on behalf of. A successful write to a proceed aspect is
	 * then recorded with [PathReservationService.recordExternalClearedSemaphore] -- closing the
	 * tracking-contract hole an untracked [DispatchDecision.SetSignalAspect] write would
	 * otherwise leave (G5, Issue #893 task A6): without this, a later
	 * [releaseRoute] for [trainName] would have no way to know this semaphore needs resetting.
	 *
	 * [trainName] `null` (equivalent to the plain 2-arg [setSignalAspect] above) intentionally
	 * records nothing -- there is no train to attribute the write to.
	 *
	 * @param semaphoreName Name of the semaphore (must exist in the network; case-sensitive).
	 * @param signal Target signal aspect.
	 * @param trainName The train this write is made on behalf of, or `null` for an unattributed
	 *   write.
	 * @return `true` if the semaphore now displays [signal]; `false` if no semaphore with that
	 *   name exists, or if the semaphore is constant and [signal] differs from its fixed aspect.
	 * @since Issue #893 (phase alpha, task A6 -- G5 attribution slice)
	 */
	override fun setSignalAspect(
		semaphoreName: String,
		signal: Signal,
		trainName: String?
	): Boolean {
		val sem =
			semaphoreByName[semaphoreName] ?: run {
				logger.debug { "setSignalAspect: unknown semaphore '$semaphoreName'" }
				return false
			}
		// Both upgrades and downgrades are permitted on a dynamic semaphore (downgrades are
		// physically hard for a train to reach due to braking, but still allowed).  A
		// *constant* semaphore (predzvěst / narážník / rychlostník) ignores writes, so the
		// post-condition below reports failure when a change to a different aspect is
		// requested — constant semaphores must stay constant.  Setting the semaphore to its
		// current aspect is a no-op that returns true.
		// Issue #1484 (rulings H1, E7): the signal of a live hold or an emergency STOP shows no proceed aspect again;
		// STOP always passes.
		if (signal.isAllowing() && heldSignalMarks?.isProceedWithheld(sem) == true) {
			logger.info { "setSignalAspect: '$semaphoreName' stays at STOP: it is held or emergency-stopped" }
			return false
		}
		sem.signal = signal
		val success = sem.signal == signal
		if (success && trainName != null) {
			pathReservationService.recordExternalClearedSemaphore(trainName, sem)
		}
		return success
	}

	// ── Helpers ───────────────────────────────────────────────────────────

	/**
	 * Scans the grid once to build a name→semaphore index.  Mirrors the strategy in
	 * [DefaultNetworkPerceptionPort.buildSemaphoreCache].
	 */
	private fun buildSemaphoreCache(): Map<String, DynamicRailSemaphore> =
		env.getRailWayNetGrid().cellsByName<DynamicRailSemaphore> { it.name }

	/**
	 * Scans the grid once to build a name→switch index ([switchesByStableName]). A switch loaded
	 * from XML always has a name (the reader generates one for an unnamed switch); a switch of a
	 * context built in code may be blank and is then addressed by the same generated form,
	 * [GeneratedElementName.switchName] (Issue #1473). A generated name that meets the name of
	 * another NodeCell never reaches this index: `DefaultSimulationContext.fromEditingContext`
	 * rejects such a network (Issue #1534). Duplicate explicit names keep the last-wins order, the
	 * documented contract of the index.
	 */
	private fun buildSwitchCache(): Map<String, DynamicRailSwitch> = env.getRailWayNetGrid().switchesByStableName().toMap()
}
