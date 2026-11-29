/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.util

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultEditingContext
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.xml.GeneratedElementName
import org.koin.core.component.get
import kotlin.test.Test

/**
 * [switchesByStableName] (Issue #1468 review): the scan both network ports key their switches by --
 * the XML name, or for a blank name the generated `SW_<x>_<y>` of the grid position.
 *
 * A FALLBACK-involved name collision (#1516 review round, Copilot thread PRRT_kwDOQyJ9Cc68uzeu) is
 * no longer the scan's business: the context rejects it when it is made (Issue #1534). The two
 * collision pins of this class moved to `NodeNameIndexTest`, onto that shared check.
 */
class SwitchesByStableNameTest : CommonKoinTestBase() {
	@Test
	fun aNamedSwitchKeepsItsName() {
		val ctx = TestTopologies.yJunctionWithSwitchSimulation().tracked()
		val grid = ctx.getRailWayNetGrid()

		val switches = grid.switchesByStableName()

		assertThat(switches.map { it.first }).containsExactly(TestTopologies.Y_JUNCTION_SWITCH)
		assertThat(switches.single().second).isSameInstanceAs(grid[TestTopologies.Y_JUNCTION_SWITCH_AT] as DynamicRailSwitch)
	}

	@Test
	fun anUnnamedSwitchGetsTheGeneratedNameOfItsPosition() {
		val ctx = TestTopologies.yJunctionWithSwitchSimulation(switchName = "").tracked()

		assertThat(ctx.getRailWayNetGrid().switchesByStableName().map { it.first })
			.containsExactly(GeneratedElementName.switchAt(TestTopologies.Y_JUNCTION_SWITCH_AT))
	}

	@Test
	fun twoBlankSwitchesAreListedUnderTheirOwnPositionFormsInScanOrder() {
		// Issue #1534: the scan no longer rejects; it lists every switch under its stable name.
		val ctx =
			laneJunction(FIRST_BLANK_AT to null, SECOND_BLANK_AT to null)
				.use { DefaultSimulationContext.fromEditingContext(it, get()) }
				.tracked()

		assertThat(ctx.getRailWayNetGrid().switchesByStableName().map { it.first })
			.containsExactly(GeneratedElementName.switchAt(FIRST_BLANK_AT), GeneratedElementName.switchAt(SECOND_BLANK_AT))
	}

	/**
	 * A straight `entry → switch(es) → exit` lane on one shared row whose switches carry the
	 * [placements] names at their grid positions, `null` for blank. The shape of
	 * `StableElementNamesTest.laneJunction`.
	 */
	private fun laneJunction(vararg placements: Pair<Point, String?>): DefaultEditingContext {
		val row = placements.first().first.y
		check(placements.all { (at, _) -> at.y == row }) { "a lane needs a single row" }
		val switchNodes: List<Pair<Point, NodeCell>> =
			placements.map { (at, name) ->
				at to RailSwitch(name ?: "", Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE)
			}
		val laneNodes: List<Pair<Point, NodeCell>> =
			listOf(Point(switchNodes.first().first.x - LANE_MARGIN, row) to InOut("J_IN", false, Cell.SpatialType.HORIZONTAL)) +
				switchNodes +
				listOf(Point(switchNodes.last().first.x + LANE_MARGIN, row) to InOut("J_OUT", true, Cell.SpatialType.HORIZONTAL))
		val context = DefaultEditingContext(60, 50)
		for ((at, cell) in laneNodes) context.putCell(at, cell)
		for (index in 0 until laneNodes.size - 1) {
			val (fromAt, fromCell) = laneNodes[index]
			val (toAt, toCell) = laneNodes[index + 1]
			context.joinCells(fromAt, toAt, SimpleTrackBlock(fromCell, toCell, 250.0, 90.0))
		}
		return context
	}

	private companion object {
		/** The gap between a lane's InOut and its nearest switch, in columns. */
		const val LANE_MARGIN = 4

		val FIRST_BLANK_AT = Point(10, 30)
		val SECOND_BLANK_AT = Point(30, 30)
	}
}
