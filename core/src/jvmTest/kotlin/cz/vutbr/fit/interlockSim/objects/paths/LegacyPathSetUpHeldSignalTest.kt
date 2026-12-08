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
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.JvmEditingContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathElement
import cz.vutbr.fit.interlockSim.objects.core.Track
import cz.vutbr.fit.interlockSim.objects.core.TrackOccupant
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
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
		val from = context.toDynamic(inOuts[0])
		val to = context.toDynamic(inOuts[1])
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
}
