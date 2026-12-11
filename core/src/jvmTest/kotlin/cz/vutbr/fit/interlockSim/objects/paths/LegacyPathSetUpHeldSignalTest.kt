/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.objects.paths

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.context.DefaultEditingContext
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.JvmEditingContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.domain.ABSOLUTE_MAX_SPEED
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.cells.forSpeed
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathElement
import cz.vutbr.fit.interlockSim.objects.core.Track
import cz.vutbr.fit.interlockSim.objects.core.TrackOccupant
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import cz.vutbr.fit.interlockSim.testutil.toSimulationContext
import cz.vutbr.fit.interlockSim.util.Point
import org.junit.jupiter.api.Test
import org.koin.test.inject

/**
 * The legacy path set-up (`AbstractPath.setUpPath`, which clears semaphores in `setUpSemaphores`) is a proceed
 * writer outside the reservation kernel, so it asks the held-signal marks too (Issue #1484 row (a), ruling H1
 * change 1: gated rather than proven unreachable). On `vyhybna.xml`, the `A -> B` path set up the legacy way
 * clears its semaphores; with every semaphore marked held it clears none.
 */
class LegacyPathSetUpHeldSignalTest : KoinTestBase() {
	private val editingContextFactory: JvmEditingContextFactory by inject()
	private val simulationContextFactory: SimulationContextFactory by inject()

	private class TestTrackOccupant(
		override val name: String
	) : TrackOccupant {
		override fun distanceToSemaphore(): Double = 0.0

		override fun nextSemaphore(): OrientedPathSeparator? = null
	}

	/** Sets up the first `inOut1 -> inOut2` path of [context] the legacy way; returns the semaphores left lit. */
	private fun litAfterLegacySetUp(
		context: DefaultSimulationContext,
		markAllHeld: Boolean
	): List<String> {
		val semaphores = context.cellsOfType<DynamicRailSemaphore>()
		if (markAllHeld) semaphores.forEach(context.getRoutingServices().getHeldSignalMarks()::markHeldSignal)
		val navigator: TopologyNavigator = context.scope.get()
		val inOuts = context.getInOuts().toList()
		val from = context.toDynamic(inOuts.first { it.name == "A" })
		val to = context.toDynamic(inOuts.first { it.name == "B" })
		val path = ArrayPath(context)
		path.add(from)
		var current: DynamicPathSeparator = from
		for (section in navigator.findAllTopologicalPaths(from, to).first()) {
			path.add(section)
			current = context.toDynamic(section.getSecondEnd(current))
			path.add(current)
		}
		configureSwitches(context, path.toList())
		path.setUpPath(from, "test-train")
		return semaphores.filter { it.signal.isAllowing() }.map { it.name }
	}

	private fun configureSwitches(
		context: DefaultSimulationContext,
		elements: List<PathElement>
	) {
		val occupant = TestTrackOccupant("test-train")
		elements.forEachIndexed { index, element ->
			if (element !is DynamicRailSwitch) return@forEachIndexed
			val previous = elements.subList(0, index).lastOrNull { it is Track } as Track?
			val next = elements.subList(index + 1, elements.size).firstOrNull { it is Track } as Track? ?: return@forEachIndexed
			val segmentFrom = context.getSegment(element, previous, next)
			val segmentTo = context.getSegment(element, next, previous)
			element.setUpPath(segmentFrom, segmentTo, element.allowedSpeed(), occupant)
		}
	}

	@Test
	fun `the legacy path set-up clears its semaphores when none is held`() {
		TestFixtures.loadShuntingSimulationContext(simulationContextFactory, editingContextFactory).use {
			assertThat(litAfterLegacySetUp(it, markAllHeld = false)).isNotEmpty()
		}
	}

	@Test
	fun `the legacy path set-up leaves every held semaphore at STOP`() {
		TestFixtures.loadShuntingSimulationContext(simulationContextFactory, editingContextFactory).use {
			assertThat(litAfterLegacySetUp(it, markAllHeld = true)).isEmpty()
		}
	}

	/**
	 * A held FACING semaphore still consumes its switch's speed (Issue #1484 review): only its own aspect write
	 * is suppressed, so the facing semaphore behind it keeps the switch-free baseline and does not inherit the
	 * consumed switch's limit. Shape `A - T - S1 - T - S2 (held) - T - W - B`, the switch's own limit lower than
	 * the baseline.
	 */
	@Test
	fun `a held facing semaphore consumes its switch speed for the unheld one behind it`() {
		val editing = DefaultEditingContext(80, 30)
		val a = InOut("A", false, Cell.SpatialType.HORIZONTAL)
		val s1 = RailSemaphore("S1", false, Cell.SpatialType.HORIZONTAL)
		val s2 = RailSemaphore("S2", false, Cell.SpatialType.HORIZONTAL)
		val w = RailSwitch("W", Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE)
		val b = InOut("B", true, Cell.SpatialType.HORIZONTAL)
		val c = InOut("C", true, Cell.SpatialType.HORIZONTAL)
		editing.putCell(Point(5, 5), a)
		editing.putCell(Point(18, 5), s1)
		editing.putCell(Point(30, 5), s2)
		editing.putCell(Point(55, 5), w)
		editing.putCell(Point(75, 5), b)
		editing.putCell(Point(60, 12), c)
		editing.joinCells(Point(5, 5), Point(18, 5), SimpleTrackBlock(a, s1, 130.0, 30.0))
		editing.joinCells(Point(18, 5), Point(30, 5), SimpleTrackBlock(s1, s2, 120.0, 11.0))
		editing.joinCells(Point(30, 5), Point(55, 5), SimpleTrackBlock(s2, w, 250.0, 30.0))
		editing.joinCells(Point(55, 5), Point(75, 5), SimpleTrackBlock(w, b, 250.0, 30.0))
		editing.joinCells(Point(55, 5), Point(60, 12), SimpleTrackBlock(w, c, 180.0, 12.0))
		editing.use {
			toSimulationContext(it).use { context ->
				val marks = context.getRoutingServices().getHeldSignalMarks()
				val semaphores = context.cellsOfType<DynamicRailSemaphore>()
				val heldS2 = semaphores.single { it.name == "S2" }
				val behindS1 = semaphores.single { it.name == "S1" }
				marks.markHeldSignal(heldS2)

				pathSetUpLegacy(context)

				assertThat(heldS2.signal, name = "the held S2 stays at STOP").isEqualTo(Signal.STOP)
				assertThat(
					behindS1.signal,
					name = "the unheld S1 keeps the switch-free baseline"
				).isEqualTo(forSpeed(ABSOLUTE_MAX_SPEED))
			}
		}
	}

	/** The legacy set-up over the `A -> B` path of the hand-built context, the switch limit configured first. */
	private fun pathSetUpLegacy(context: DefaultSimulationContext) {
		val navigator: TopologyNavigator = context.scope.get()
		val inOuts = context.getInOuts().toList()
		val from = context.toDynamic(inOuts.first { it.name == "A" })
		val to = context.toDynamic(inOuts.first { it.name == "B" })
		val path = ArrayPath(context)
		path.add(from)
		var current: DynamicPathSeparator = from
		for (section in navigator.findAllTopologicalPaths(from, to).first()) {
			path.add(section)
			current = context.toDynamic(section.getSecondEnd(current))
			path.add(current)
		}
		val pathElements = path.toList()
		pathElements.forEachIndexed { index, element ->
			if (element !is DynamicRailSwitch) return@forEachIndexed
			val previous = pathElements.subList(0, index).lastOrNull { it is Track } as Track?
			val next =
				pathElements.subList(index + 1, pathElements.size).firstOrNull { it is Track } as Track?
					?: return@forEachIndexed
			element.setUpPath(
				context.getSegment(element, previous, next),
				context.getSegment(element, next, previous),
				element.allowedSpeed(),
				testOccupant
			)
		}
		path.setUpPath(from, "test-train")
	}

	private val testOccupant: TrackOccupant =
		object : TrackOccupant {
			override val name: String = "test-train"

			override fun distanceToSemaphore(): Double = 0.0

			override fun nextSemaphore(): OrientedPathSeparator? = null
		}
}
