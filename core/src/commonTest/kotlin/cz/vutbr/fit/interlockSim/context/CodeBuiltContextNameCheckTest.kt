/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.context

import assertk.assertFailure
import assertk.assertions.contains
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.message
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.util.Point
import cz.vutbr.fit.interlockSim.xml.GeneratedElementName
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Issue #1534 (Goal 9B): a context built in code must reject what the XML load rejects. A blank
 * switch is addressed by the generated `SW_<x>_<y>` of its grid position
 * ([GeneratedElementName.switchName]); when that name is already the explicit name of ANY other
 * NodeCell -- a semaphore or an InOut as well as a switch -- [DefaultSimulationContext.fromEditingContext]
 * fails and names both positions, the code-built twin of the XML load's check.
 *
 * Runs in `commonTest`, so it also holds on `:core:linuxX64Test`.
 */
class CodeBuiltContextNameCheckTest : CommonKoinTestBase() {
	@Test
	fun anExplicitSemaphoreScannedBeforeTheBlankSwitchHoldingItsGeneratedNameFailsTheContext() {
		// The issue's shape: the semaphore at (10,30) is named SW_30_30, the generated name of the
		// blank switch at (30,30); the actuator port's separate switch and semaphore maps never saw it.
		val lane =
			lane(
				SEMAPHORE_BEFORE_AT to RailSemaphore(BLANK_SWITCH_NAME, true, Cell.SpatialType.HORIZONTAL),
				BLANK_SWITCH_AT to blankSwitch()
			)

		assertContextFails(lane, BLANK_SWITCH_NAME, BLANK_SWITCH_AT, SEMAPHORE_BEFORE_AT)
	}

	@Test
	fun anExplicitSemaphoreScannedAfterTheBlankSwitchHoldingItsGeneratedNameFailsTheContext() {
		// The symmetric order: the blank switch comes first in the grid scan, the semaphore second.
		val lane =
			lane(
				BLANK_SWITCH_AT to blankSwitch(),
				SEMAPHORE_AFTER_AT to RailSemaphore(BLANK_SWITCH_NAME, true, Cell.SpatialType.HORIZONTAL)
			)

		assertContextFails(lane, BLANK_SWITCH_NAME, BLANK_SWITCH_AT, SEMAPHORE_AFTER_AT)
	}

	@Test
	fun anInOutHoldingTheGeneratedNameOfABlankSwitchFailsTheContext() {
		// The lane's entry InOut carries the generated name of the blank switch.
		val lane = lane(BLANK_SWITCH_AT to blankSwitch(), entryName = BLANK_SWITCH_NAME)

		assertContextFails(lane, BLANK_SWITCH_NAME, BLANK_SWITCH_AT, Point(BLANK_SWITCH_AT.x - LANE_MARGIN, ROW))
	}

	@Test
	fun anExplicitSwitchNamedItsOwnPositionFormNextToABlankSwitchBuildsTheContext() {
		// An explicit name equal to the switch's OWN position form is no clash, and neither is the
		// generated name of another blank switch next to it.
		val ownPositionName = GeneratedElementName.switchAt(SEMAPHORE_BEFORE_AT)
		lane(
			SEMAPHORE_BEFORE_AT to RailSwitch(ownPositionName, Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE),
			BLANK_SWITCH_AT to blankSwitch()
		).use { DefaultSimulationContext.fromEditingContext(it, get()) }
			.tracked()
	}

	private fun assertContextFails(
		lane: DefaultEditingContext,
		name: String,
		blankAt: Point,
		holderAt: Point
	) {
		lane.use { editing ->
			assertFailure { DefaultSimulationContext.fromEditingContext(editing, get()).tracked() }
				.isInstanceOf<IllegalArgumentException>()
				.message()
				.isNotNull()
				.contains(name, "RailSwitch at ${label(blankAt)}", label(holderAt), FIX_HINT)
		}
	}

	private fun blankSwitch(): RailSwitch = RailSwitch("", Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE)

	/**
	 * A straight `entry → nodes → exit` lane on row [ROW] holding the [placements] at their grid
	 * positions, the shape of `StableElementNamesTest.laneJunction` with any NodeCell in the middle.
	 */
	private fun lane(
		vararg placements: Pair<Point, NodeCell>,
		entryName: String = "J_IN"
	): DefaultEditingContext {
		check(placements.all { (at, _) -> at.y == ROW }) { "a lane needs a single row" }
		val nodes: List<Pair<Point, NodeCell>> =
			listOf(
				Point(placements.first().first.x - LANE_MARGIN, ROW) to InOut(entryName, false, Cell.SpatialType.HORIZONTAL)
			) +
				placements +
				listOf(Point(placements.last().first.x + LANE_MARGIN, ROW) to InOut("J_OUT", true, Cell.SpatialType.HORIZONTAL))
		val context = DefaultEditingContext(60, 50)
		for ((at, cell) in nodes) context.putCell(at, cell)
		for (index in 0 until nodes.size - 1) {
			val (fromAt, fromCell) = nodes[index]
			val (toAt, toCell) = nodes[index + 1]
			context.joinCells(fromAt, toAt, SimpleTrackBlock(fromCell, toCell, 250.0, 90.0))
		}
		return context
	}

	private companion object {
		const val ROW = 30

		/** The gap between a lane's InOut and its nearest node, in columns. */
		const val LANE_MARGIN = 4

		val BLANK_SWITCH_AT = Point(30, 30)

		/** The generated form of [BLANK_SWITCH_AT]: the name every clash test gives another node. */
		val BLANK_SWITCH_NAME = GeneratedElementName.switchAt(BLANK_SWITCH_AT)
		val SEMAPHORE_BEFORE_AT = Point(10, 30)
		val SEMAPHORE_AFTER_AT = Point(45, 30)

		/** The fix the code-built rejection names. */
		const val FIX_HINT = "explicit name in code or move it to another position"

		/** The position label of the generated-name diagnostics, `(<x>,<y>)`. */
		fun label(at: Point): String = "(${at.x},${at.y})"
	}
}
