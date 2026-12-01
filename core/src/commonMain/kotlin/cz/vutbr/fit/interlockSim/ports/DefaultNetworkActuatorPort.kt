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

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.sim.ApprovesTrains
import cz.vutbr.fit.interlockSim.sim.InterlockingFacade
import cz.vutbr.fit.interlockSim.sim.ProvidesDispatchLoopObservation
import cz.vutbr.fit.interlockSim.sim.resolveEndpoint
import cz.vutbr.fit.interlockSim.sim.toRouteResponse
import cz.vutbr.fit.interlockSim.sim.unresolvedEndpointDenial
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.cellsByName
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
 * The `requestRoute` method has one body, `reserveByEndpoints` (Issue #1459, SP3.1 #1456 Q1): it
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

	override fun requestRoute(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String
	): RouteRequestResult {
		require(trainName.isNotBlank()) { "trainName must be non-blank" }
		return reserveByEndpoints(trainName, fromEndpointName, toEndpointName)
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
	 * 3. **Kernel:** [PathReservationService.reservePath], then the one mapping `toRouteResponse` →
	 *    [classifyDenial].
	 */
	private fun reserveByEndpoints(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String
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
				?: return classifyDenial(trainName, fromEndpointName, toEndpointName, unresolvedEndpointDenial(fromEndpointName))
		val to =
			resolveEndpoint(toEndpointName, inOutByName, semaphoreByName)
				?: return classifyDenial(trainName, fromEndpointName, toEndpointName, unresolvedEndpointDenial(toEndpointName))
		val response =
			pathReservationService
				.reservePath(trainName, from, to)
				.toRouteResponse(trainName, fromEndpointName, toEndpointName)
		return when (response) {
			is InterlockingFacade.RouteResponse.Granted ->
				RouteRequestResult.Reserved(
					trainName = trainName,
					blocksCount = response.lockedRoute.blocks.size
				)
			is InterlockingFacade.RouteResponse.Denied ->
				classifyDenial(trainName, fromEndpointName, toEndpointName, response)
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

	/**
	 * The **one** mapping across the facade → port boundary (Issue #968, owner ruling D7): translates
	 * an [InterlockingFacade.RouteResponse.Denied] into its [RouteRequestResult]. The one body of
	 * [requestRoute] goes through it, so one kernel outcome always classifies the same way. Since
	 * Issue #1459 the [InterlockingFacade.RouteResponse.DenialCause.ConditionFailed] arm is reached by
	 * no caller (only the facade's four-condition `requestRoute` produced that cause); #1460 deletes
	 * the chain.
	 *
	 * The `when` branches on [InterlockingFacade.RouteResponse.DenialCause] with no `else`, so a new
	 * cause is a compile error here rather than a silent collapse (the defect Issue #834 task
	 * alpha-7a fixed).
	 *
	 * @since Issue #834 (SP2c.11 — Goal 10, task alpha-7a)
	 */
	private fun classifyDenial(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String,
		response: InterlockingFacade.RouteResponse.Denied
	): RouteRequestResult =
		when (val cause = response.cause) {
			is InterlockingFacade.RouteResponse.DenialCause.NoPath -> {
				logger.debug { "requestRoute: no topology path $fromEndpointName → $toEndpointName" }
				RouteRequestResult.NoRouteExists(fromEndpointName, toEndpointName)
			}
			is InterlockingFacade.RouteResponse.DenialCause.AllPathsBlocked -> {
				logger.debug {
					"requestRoute: all paths blocked $fromEndpointName → $toEndpointName " +
						"(attempted: ${cause.attemptedPaths})"
				}
				RouteRequestResult.AllPathsBlocked(cause.attemptedPaths)
			}
			is InterlockingFacade.RouteResponse.DenialCause.Conflict -> {
				logger.warn {
					"requestRoute: conflict reserving $fromEndpointName → $toEndpointName for " +
						"$trainName — block '${cause.blockName ?: "unnamed"}' " +
						"owned by '${cause.existingOwner}'"
				}
				RouteRequestResult.Conflict(
					blockName = cause.blockName,
					existingOwner = cause.existingOwner
				)
			}
			is InterlockingFacade.RouteResponse.DenialCause.NonContiguousStart -> {
				// Issue #893 (task A-R1b): the reason is preserved verbatim -- the agent prompt
				// renders it unchanged (AppliedOutcome.OriginNotContiguous).
				logger.warn {
					"requestRoute: non-contiguous origin for $trainName " +
						"($fromEndpointName → $toEndpointName): ${response.reason}"
				}
				RouteRequestResult.OriginNotContiguous(fromEndpointName, response.reason)
			}
			is InterlockingFacade.RouteResponse.DenialCause.UnresolvedEndpoint -> {
				// Issue #973: the refusal never reached pathfinding, so it is not "no topological
				// path" -- name the endpoint the caller has to correct instead.
				logger.warn {
					"requestRoute: unresolved endpoint '${cause.endpointName}' for $trainName " +
						"($fromEndpointName → $toEndpointName): ${response.reason}"
				}
				RouteRequestResult.UnresolvedEndpoint(cause.endpointName)
			}
			is InterlockingFacade.RouteResponse.DenialCause.ConditionFailed -> {
				// A four-condition requestRoute refusal (Issue #834 review finding #2): the kernel
				// denied before/without a reservation-service outcome, so there is no candidate-path
				// count and no owning train — but the retryability flag is meaningful
				// (a block occupied by another train is transient; an empty route is permanent).
				// Preserve the flag rather than collapsing onto NoRouteExists (which would mislabel
				// transient contention as permanent) or AllPathsBlocked (which would invent a count).
				if (cause.retryable) {
					logger.warn {
						"requestRoute: four-condition refusal (transient) for $trainName " +
							"($fromEndpointName → $toEndpointName): ${response.reason}"
					}
				} else {
					logger.warn {
						"requestRoute: four-condition refusal (permanent) for $trainName " +
							"($fromEndpointName → $toEndpointName): ${response.reason}"
					}
				}
				RouteRequestResult.ConditionFailed(response.reason, cause.retryable)
			}
			is InterlockingFacade.RouteResponse.DenialCause.GeometricallyImpossible -> {
				// Issue #903: a permanent geometric impossibility; the reason is preserved verbatim.
				logger.warn {
					"requestRoute: geometrically impossible route for $trainName " +
						"($fromEndpointName → $toEndpointName): ${cause.reason}"
				}
				RouteRequestResult.GeometricallyImpossible(cause.reason)
			}
			is InterlockingFacade.RouteResponse.DenialCause.DivergesFromHeldRoute -> {
				// Issue #1066: the reason is preserved.
				logger.warn {
					"requestRoute: route diverges from the held route for $trainName " +
						"($fromEndpointName → $toEndpointName): ${cause.reason}"
				}
				RouteRequestResult.DivergesFromHeldRoute(cause.heldTarget, cause.reason)
			}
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
			changedState = release.changedState
		)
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
