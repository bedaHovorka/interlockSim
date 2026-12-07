/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.util.switchesByStableName

/**
 * The live [SwitchConditionReader] of a simulation context, read on the simulation thread at the drain:
 * the switch's own lock, the occupancy of the sections it bounds, and the flank claims of the context's
 * [PathReservationRegistry].
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
class EnvironmentSwitchConditions(
	context: SimulationContext
) : SwitchConditionReader {
	private val switches: Map<String, DynamicRailSwitch> = context.getRailWayNetGrid().switchesByStableName().toMap()
	private val blocks: List<DynamicTrackBlock> =
		context
			.getGraph()
			.values()
			.filterIsInstance<DynamicTrackBlock>()
			.toList()
	private val registry: PathReservationRegistry = context.scope.get()

	override fun conditionOf(switchName: String): SwitchCondition {
		val switch = switches[switchName] ?: return SwitchCondition.UNKNOWN
		return when {
			switch.locked -> SwitchCondition.LOCKED_IN_ROUTE
			blocks.any { it.getState() == TrackFacility.State.OCCUPIED && it.isBoundedBy(switch) } -> SwitchCondition.OCCUPIED
			registry.isFlankProtected(switch) -> SwitchCondition.FLANK_PROTECTED
			else -> SwitchCondition.FREE
		}
	}

	private fun DynamicTrackBlock.isBoundedBy(switch: DynamicRailSwitch): Boolean =
		ends().any { it == switch || it == switch.staticRef }
}
