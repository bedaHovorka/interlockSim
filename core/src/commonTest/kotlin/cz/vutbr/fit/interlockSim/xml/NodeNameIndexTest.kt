/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.xml

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.message
import cz.vutbr.fit.interlockSim.context.DefaultEditingContext
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.util.Point
import kotlin.test.Test

/**
 * [NodeNameIndex] (Issue #1534): the one generated-name uniqueness check over all NodeCells, shared
 * by the XML load and `DefaultSimulationContext.fromEditingContext`, and the stable name→position
 * map it returns.
 *
 * The two switch-switch collision pins came here from `SwitchesByStableNameTest`, where the
 * perception-side scan rejected them before the check moved into the context (#1516 review round,
 * Copilot thread PRRT_kwDOQyJ9Cc68uzeu).
 */
class NodeNameIndexTest : CommonKoinTestBase() {
	@Test
	fun aGeneratedSwitchNameCollidingWithAnEarlierExplicitNameFailsTheCheck() {
		// The blank switch at (30,30) generates SW_30_30, already the explicit name of the switch
		// at (10,30) -- the one the x-outer scan reaches first.
		grid(EXPLICIT_AT to switch(COLLISION_NAME), BLANK_AT to switch("")).use { ctx ->
			assertFailure { NodeNameIndex.requireCodeBuiltNamesUnique(ctx.getRailWayNetGrid()) }
				.isInstanceOf<IllegalArgumentException>()
				.message()
				.isNotNull()
				.contains(COLLISION_NAME, "RailSwitch at ${label(BLANK_AT)}", label(EXPLICIT_AT), NodeNameIndex.CODE_FIX)
		}
	}

	@Test
	fun aGeneratedSwitchNameCollidingWithALaterExplicitNameAlsoFailsTheCheck() {
		// The mirror scan order: the blank switch at (20,30) comes first, the switch explicitly
		// named SW_20_30 at (40,30) second; the outcome must not depend on the order.
		grid(MIRROR_BLANK_AT to switch(""), MIRROR_EXPLICIT_AT to switch(MIRROR_NAME)).use { ctx ->
			assertFailure { NodeNameIndex.requireCodeBuiltNamesUnique(ctx.getRailWayNetGrid()) }
				.isInstanceOf<IllegalArgumentException>()
				.message()
				.isNotNull()
				.contains(MIRROR_NAME, "RailSwitch at ${label(MIRROR_BLANK_AT)}", label(MIRROR_EXPLICIT_AT), NodeNameIndex.CODE_FIX)
		}
	}

	@Test
	fun theCheckReturnsEveryStableNodeNameWithItsPosition() {
		// The basis of a single name index: InOuts, semaphores and switches in one map, a blank
		// switch under its generated form, a blank semaphore of a code-built grid left out.
		grid(
			EXPLICIT_AT to InOut("J_IN", false, Cell.SpatialType.HORIZONTAL),
			MIRROR_BLANK_AT to RailSemaphore("S1", true, Cell.SpatialType.HORIZONTAL),
			BLANK_AT to switch(""),
			MIRROR_EXPLICIT_AT to RailSemaphore(true, Cell.SpatialType.HORIZONTAL)
		).use { ctx ->
			assertThat(NodeNameIndex.requireCodeBuiltNamesUnique(ctx.getRailWayNetGrid())).isEqualTo(
				mapOf("J_IN" to EXPLICIT_AT, "S1" to MIRROR_BLANK_AT, COLLISION_NAME to BLANK_AT)
			)
		}
	}

	@Test
	fun theXmlRejectionNamesTheXmlFix() {
		// The XML load passes its generated names and XML_FIX: the message the reader always gave.
		grid(
			EXPLICIT_AT to RailSemaphore(COLLISION_NAME, true, Cell.SpatialType.HORIZONTAL),
			BLANK_AT to switch(COLLISION_NAME)
		).use { ctx ->
			assertFailure {
				NodeNameIndex.requireGeneratedNamesUnique(
					ctx.getRailWayNetGrid(),
					mapOf(BLANK_AT to COLLISION_NAME),
					NodeNameIndex.XML_FIX
				)
			}.message().isEqualTo(
				"The unnamed RailSwitch at (30,30) gets the generated name SW_30_30, " +
					"which is already the name of the element at (10,30); " +
					"give the RailSwitch at (30,30) a name attribute in the XML"
			)
		}
	}

	/** An editing grid holding the [placements]; the check reads names only, so no tracks are laid. */
	private fun grid(vararg placements: Pair<Point, NodeCell>): DefaultEditingContext {
		val context = DefaultEditingContext(60, 50)
		for ((at, cell) in placements) context.putCell(at, cell)
		return context
	}

	private fun switch(name: String): RailSwitch =
		RailSwitch(name, Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE)

	private companion object {
		/** The blank switch of the first pin: its position form meets the explicit holder scanned before it. */
		val BLANK_AT = Point(30, 30)

		/** The explicit holder of [BLANK_AT]'s generated form, reached by the scan first. */
		val EXPLICIT_AT = Point(10, 30)

		/** The generated form of [BLANK_AT]. */
		val COLLISION_NAME = GeneratedElementName.switchAt(BLANK_AT)

		/** The mirror pin's blank switch: it comes before [MIRROR_EXPLICIT_AT] in the scan. */
		val MIRROR_BLANK_AT = Point(20, 30)

		/** The mirror pin's explicit holder of that form, reached by the scan second. */
		val MIRROR_EXPLICIT_AT = Point(40, 30)

		/** The generated form of [MIRROR_BLANK_AT]. */
		val MIRROR_NAME = GeneratedElementName.switchAt(MIRROR_BLANK_AT)

		/** The position label of the generated-name diagnostics, `(<x>,<y>)`. */
		fun label(at: Point): String = "(${at.x},${at.y})"
	}
}
