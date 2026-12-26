/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.10 (#1465): build a route precondition the way a planner would, from a twin context.
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RouteFinder
import cz.vutbr.fit.interlockSim.context.navigation.DEFAULT_MAX_PATH_DEPTH
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PlannedRoute
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.ports.PreconditionResolution
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.RoutePreconditionResolver
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.SwitchSetting
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import cz.vutbr.fit.interlockSim.util.switchesByStableName

/** The snapshot tick N the precondition tests plan on. */
const val PLANNED_AT_TICK = 7L

/** The drain tick D the precondition tests carry a plan out at. */
const val DRAINED_AT_TICK = 9L

/**
 * Builds a [RoutePrecondition] by construction (Issue #1465, ruling R4): reserve `(from, to)` for [trainId]
 * on [twin] with today's path (no precondition) and read back the reserved candidate's sections and the
 * switches the reservation claimed. The precondition is therefore exactly what today's commit needs. [twin]
 * is used up: it holds the reservation afterwards.
 */
fun preconditionFromTwin(
	twin: DefaultSimulationContext,
	trainId: String,
	from: String,
	to: String,
	snapshotTick: Long = PLANNED_AT_TICK,
	routeKey: String? = "$from-$to"
): RoutePrecondition {
	val service = twin.getRoutingServices().getPathReservationService()
	val registry: PathReservationRegistry = twin.scope.get()
	val start = separatorNamed(twin, from)
	val target = separatorNamed(twin, to)
	val candidates = candidatePathsOf(twin, start, target)
	val switchesBefore = registry.getSwitches(trainId).toSet()
	val result = service.reservePath(trainId, start, target)
	check(result is PathReservationService.ReservationResult.Success) { "The twin must grant $from -> $to: $result" }
	val owned = registry.getBlocks(trainId).toSet()
	val path =
		candidates.first { candidate ->
			candidate.all { it.getTrackBlock() in owned } &&
				result.reservedBlocks.all { block -> candidate.any { it.getTrackBlock() === block } }
		}
	val ids = sectionIdsOf(twin)
	val names = switchNames(twin)
	return RoutePrecondition(
		snapshotTick = snapshotTick,
		routeKey = routeKey,
		fromName = from,
		sectionIds = path.map { ids.getValue(it.getTrackBlock() as DynamicTrackBlock) },
		switchSettings =
			(registry.getSwitches(trainId) - switchesBefore).map { SwitchSetting(names.getValue(it), it.conf) }
	)
}

/** The candidate paths the kernel enumerates for `(start, target)`, in its order. */
fun candidatePathsOf(
	context: DefaultSimulationContext,
	start: DynamicPathSeparator,
	target: DynamicPathSeparator
) = if (start is DynamicInOut && target is DynamicInOut) {
	context.scope
		.get<RouteFinder>()
		.findRoutes(start.staticRef, target.staticRef, context)
		.map { it.segments }
} else {
	context.scope.get<TopologyNavigator>().findAllSwitchConstrainedPaths(start, target, DEFAULT_MAX_PATH_DEPTH)
}

/** [precondition] resolved against [context]'s live elements, drained at [drainTick]. */
fun plannedRouteOf(
	context: DefaultSimulationContext,
	trainId: String,
	from: String,
	to: String,
	precondition: RoutePrecondition,
	drainTick: Long = DRAINED_AT_TICK
): PlannedRoute {
	val resolution =
		RoutePreconditionResolver(context, context.getRailWayNetGrid().switchesByStableName().toMap())
			.resolve(trainId, from, to, RouteRecheck(precondition, drainTick))
	check(resolution is PreconditionResolution.Resolved) { "The precondition must resolve: $resolution" }
	return resolution.planned
}

/** The InOut or semaphore named [name] in [context]. */
fun separatorNamed(
	context: DefaultSimulationContext,
	name: String
): DynamicPathSeparator =
	context
		.getInOuts()
		.map { context.toDynamic(it) }
		.filterIsInstance<DynamicInOut>()
		.firstOrNull { it.name == name }
		?: context.cellsOfType<DynamicRailSemaphore>().first { it.name == name }

/** Each switch of [context] by its stable name, inverted. */
fun switchNames(context: DefaultSimulationContext): Map<DynamicRailSwitch, String> =
	context.getRailWayNetGrid().switchesByStableName().associate { (name, switch) -> switch to name }

/**
 * The railway state a commit leaves, by name only, so two twin contexts compare equal: [trainId]'s blocks
 * as section ids, every switch's position, lock and owner, every semaphore's aspect and [trainId]'s
 * PathInfo endpoints and section ids.
 */
data class CommitState(
	val blocks: List<String>,
	val switches: Map<String, Triple<String, Boolean, String?>>,
	val aspects: Map<String, Signal>,
	val pathInfo: List<String>?
)

/** The [CommitState] of [trainId] on [context]. */
fun commitStateOf(
	context: DefaultSimulationContext,
	trainId: String
): CommitState {
	val registry: PathReservationRegistry = context.scope.get()
	val ids = sectionIdsOf(context)
	val pathInfo = registry.getPathInfo(trainId)
	return CommitState(
		blocks = registry.getBlocks(trainId).map { ids.getValue(it) },
		switches =
			switchNames(context).entries.associate { (switch, name) ->
				name to Triple(switch.conf.name, switch.locked, registry.getSwitchOwner(switch))
			},
		aspects = context.cellsOfType<DynamicRailSemaphore>().associate { it.name to it.signal },
		pathInfo =
			pathInfo?.let { info ->
				listOf(info.start.toString(), info.target.toString()) +
					info.reservedPath.filterIsInstance<TrackSection>().map { ids.getValue(it.getTrackBlock() as DynamicTrackBlock) }
			}
	)
}
