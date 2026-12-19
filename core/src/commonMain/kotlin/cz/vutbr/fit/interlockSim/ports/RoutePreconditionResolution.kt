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

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.PlannedRoute
import cz.vutbr.fit.interlockSim.context.navigation.PlannedSection
import cz.vutbr.fit.interlockSim.context.navigation.PlannedSwitch
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.PreconditionChangedText
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/** What [RoutePreconditionResolver.resolve] gives: the plan on live elements, or the fail-closed refusal. */
internal sealed interface PreconditionResolution {
	/** Every name resolved. */
	data class Resolved(
		val planned: PlannedRoute
	) : PreconditionResolution

	/** A name did not resolve; the kernel is not asked. */
	data class Refused(
		val result: RouteRequestResult.PreconditionChanged
	) : PreconditionResolution
}

/**
 * Resolves a [RouteRecheck]'s names to the live elements of [env] (Issue #1465, ruling R3.3): the origin name
 * must equal the request's origin, every sectionId must name a block and every switch name a switch. The
 * first name that fails gives a fail-closed [RouteRequestResult.PreconditionChanged]; nothing is touched.
 *
 * The sectionId index is built lazily, on the first recheck, so a port that never receives one never builds
 * it.
 *
 * @param switchByName the port's switch index (`switchesByStableName`)
 */
internal class RoutePreconditionResolver(
	private val env: SimulationEnvironment,
	private val switchByName: Map<String, DynamicRailSwitch>
) {
	private val blockBySectionId by lazy { sectionIdsOf(env).entries.associate { (block, id) -> id to block } }

	fun resolve(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String,
		recheck: RouteRecheck
	): PreconditionResolution {
		val precondition = recheck.precondition
		val refuse = { element: ConflictElement, tail: String ->
			PreconditionResolution.Refused(refusal(trainName, fromEndpointName, toEndpointName, recheck, element, tail))
		}
		if (precondition.fromName != fromEndpointName) {
			return refuse(
				ConflictElement(ConflictKind.ENDPOINT, precondition.fromName),
				PreconditionChangedText.originDiffers(precondition.fromName, fromEndpointName)
			)
		}
		val sections =
			precondition.sectionIds.map { id ->
				val block =
					blockBySectionId[id]
						?: return refuse(ConflictElement(ConflictKind.SECTION, id), PreconditionChangedText.unknownSection(id))
				PlannedSection(id, block)
			}
		val switches =
			precondition.switchSettings.map { setting ->
				val switch =
					switchByName[setting.switchName]
						?: return refuse(
							ConflictElement(ConflictKind.SWITCH, setting.switchName, required = setting.conf),
							PreconditionChangedText.unknownSwitch(setting.switchName)
						)
				PlannedSwitch(setting.switchName, switch, setting.conf)
			}
		return PreconditionResolution.Resolved(
			PlannedRoute(
				snapshotTick = precondition.snapshotTick,
				drainTick = recheck.drainTick,
				routeKey = precondition.routeKey,
				fromName = precondition.fromName,
				sections = sections,
				switches = switches,
				sectionsMustBeFree = recheck.replacesRouteId != null,
				replacesRouteId = recheck.replacesRouteId?.let(RouteIds::parse)
			)
		)
	}

	private fun refusal(
		trainName: String,
		fromEndpointName: String,
		toEndpointName: String,
		recheck: RouteRecheck,
		element: ConflictElement,
		tail: String
	): RouteRequestResult.PreconditionChanged {
		val n = recheck.precondition.snapshotTick
		val d = recheck.drainTick
		val detail = PreconditionChangedText.detail(n, d, tail)
		logger.info {
			"requestRoute: precondition of '$trainName' ($fromEndpointName → $toEndpointName) fails closed: $detail"
		}
		return RouteRequestResult.PreconditionChanged(
			trainName,
			fromEndpointName,
			toEndpointName,
			n,
			d,
			Denial.PreconditionChanged(DenialCode.PRECONDITION_CHANGED, detail, conflictAt = element, n = n, d = d)
		)
	}
}
