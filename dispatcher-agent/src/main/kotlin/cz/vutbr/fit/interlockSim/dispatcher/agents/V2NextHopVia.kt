/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * The `via` of a V2 NEXT SECTION line (ruling D2 on #1639, traffic-simulation-expert, 2026-12-16): every offered hop
 * must be a call the pre-check accepts on the cycle's snapshot. Where more than one route from the train's origin
 * reaches the target, `set_route(train, target)` is refused `AMBIGUOUS_TARGET` (ADR part 2 §2.3: no tie is broken by
 * cost), so the line names the key alias of the resolver's route: the first route, in search order, of the route
 * table's pair from the hop's start signal to its target (the order the reservation search tries, as
 * [RouteTable.firstOfferedEntryRoute] reads it).
 *
 * Pure: the result depends only on its arguments. Pinned on real runs by `V2NextSectionHintPreCheckTest`.
 */
object V2NextHopVia {
	/**
	 * The key alias to offer as `via` for [hop] of [train], or `null` when the call needs none: the call with no
	 * `via` is not refused `AMBIGUOUS_TARGET`, or the table has no keyed route for the hop's pair, or the call with
	 * the alias would be refused as well (then the line stays as it was, with no `via`).
	 */
	fun of(
		train: String,
		hop: NextHopOutcome.Hop,
		snapshot: DispatchLoopSnapshot,
		routeTable: RouteTable
	): String? {
		val plain = CommandTranslator.preCheck(snapshot, routeTable, HighLevelCommand.SetRoute(train, hop.toTargetName))
		if (plain?.denial?.code != DenialCode.AMBIGUOUS_TARGET) return null
		val key =
			(routeTable.lookup(hop.fromSignalName, hop.toTargetName) as? RouteLookup.Found)
				?.routes
				?.firstNotNullOfOrNull { it.routeKey }
				?: return null
		val alias = routeTable.keyAliases[key] ?: return null
		val withVia = HighLevelCommand.SetRoute(train, hop.toTargetName, alias)
		return alias.takeIf { CommandTranslator.preCheck(snapshot, routeTable, withVia) == null }
	}
}
