/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP4.5 (#1471) / SP4.8 (#1583): the route-table oracle shared by the off-thread read tests.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.util.DynamicWrapperUtils
import cz.vutbr.fit.interlockSim.util.cellsOfType
import cz.vutbr.fit.interlockSim.util.sectionIdsOf

/**
 * The navigator answer a #1471 [RouteTable] must equal, and a deep value read of a table, shared by
 * `RouteTableOffThreadReadTest` and `PlanningSnapshotOffThreadPrahaTest`.
 *
 * An answer is keyed `"elementary"` and `"through"`, each a map from [RoutePair] to the routes as
 * `sectionId` lists.
 */
internal object RouteTableNavigatorOracle {
	/** A deep value copy of every answer of [table], read through its lookup functions. */
	fun readAll(table: RouteTable): RouteTable =
		RouteTable(
			table.pairs.associateWith { copyOf(table.lookup(it.fromName, it.toName)) },
			table.throughRoutes.keys.associateWith { copyOf(table.throughLookup(it.fromName, it.toName)) }
		)

	/** The answer [table] gives, in the shape of [navigatorAnswer]. */
	fun answerOf(table: RouteTable): Map<String, Map<RoutePair, List<List<String>>>> {
		fun ids(lookup: RouteLookup): List<List<String>> =
			(lookup as? RouteLookup.Found)?.routes?.map { it.sectionIds }.orEmpty()
		return mapOf(
			"elementary" to table.routes.mapValues { ids(it.value) },
			"through" to table.throughRoutes.mapValues { ids(it.value) }
		)
	}

	/** The navigator's answer (R1 of the #1471 ruling), by pair, mapped to `sectionId`s; call it on the sim thread. */
	fun navigatorAnswer(ctx: SimulationContext): Map<String, Map<RoutePair, List<List<String>>>> {
		val navigator = ctx.getRoutingServices().getTopologyNavigator()
		val sectionId = sectionIdsOf(ctx)

		fun ids(path: List<TrackSection>): List<String> = path.map { checkNotNull(sectionId[it]) }
		val through = mutableMapOf<RoutePair, List<List<String>>>()
		val inOuts = ctx.getInOuts().toList()
		for (from in inOuts) {
			for (to in inOuts) {
				if (from === to) continue
				through[RoutePair(nameOf(from), nameOf(to))] =
					navigator.findAllSwitchConstrainedPaths(from, to, DEFAULT_MAX_PATH_DEPTH).map(::ids)
			}
		}
		val elementary = mutableMapOf<RoutePair, List<List<String>>>()
		val discovery = ReservationTargetDiscovery(navigator, ctx)
		for (start in ctx.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>() + inOuts) {
			val (dynamicStart, forward) = discovery.resolveForwardSection(start, "test", warnOnMiss = false) ?: continue
			for (target in discovery.findNextSemaphoresVia(dynamicStart, forward)) {
				val paths =
					navigator
						.findAllSwitchConstrainedPaths(dynamicStart, target, DEFAULT_MAX_PATH_DEPTH)
						.filter { it.isNotEmpty() && it.first() == forward }
				if (paths.isNotEmpty()) elementary[RoutePair(nameOf(start), nameOf(target))] = paths.map(::ids)
			}
		}
		return mapOf("elementary" to elementary, "through" to through)
	}

	private fun copyOf(lookup: RouteLookup?): RouteLookup =
		when (lookup) {
			null -> {
				error("a tabled pair looked up as null")
			}

			is RouteLookup.Found -> {
				RouteLookup.Found(
					lookup.routes.map {
						it.copy(
							sectionIds = it.sectionIds.toList(),
							sectionCosts = it.sectionCosts.map { cost -> cost.copy() },
							switchSettings = it.switchSettings.map { setting -> setting.copy() },
							signalNames = it.signalNames.toList()
						)
					}
				)
			}

			else -> {
				lookup
			}
		}

	private fun nameOf(separator: PathSeparator): String =
		(DynamicWrapperUtils.unwrapToStatic(separator) as NodeCell).getName()
}
