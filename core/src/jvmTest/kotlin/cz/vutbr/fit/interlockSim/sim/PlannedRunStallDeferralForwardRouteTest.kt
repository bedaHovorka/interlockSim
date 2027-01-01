/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1986: the stall deferral reads only the routes through the forward section.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetDiscovery
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * The verdict of [PlannedRunStallDeferral] backs a wait only over a route that leaves through the forward section of the
 * signal the train waits at and ends facing the train (Issue #1986, the rule of Issue #1922).
 *
 * The layout is `vyhybna.xml` with one signal-free track between two new switches: `X` (between `zA` and `vA`) and `Y`
 * (between `vB` and `zB`). The waiter stands at `doB1`. Its forward routes go over `vB` to `B` and, round the new
 * track, to `doB2`. A second way to `doB2` leaves `doB1` at its rear (over `k1`, `doA1`, `vA`, `X`, `Y`, `vB`).
 *
 * ```
 *                  doA1 --------k1-------- doB1
 *   A -- zA -- X -- vA                      vB -- Y -- zB -- B
 *               \    doA2 ------k2------ doB2     /
 *                \_______________________________/
 * ```
 */
@DisplayName("Stall deferral reads only the forward routes (Issue #1986)")
class PlannedRunStallDeferralForwardRouteTest : KoinTestBase() {
	private lateinit var context: DefaultSimulationContext
	private lateinit var registry: PathReservationRegistry

	@BeforeEach
	fun load() {
		context = CommonTestFixtures.parseSimulationContext(RING_XML, get()).tracked()
		registry = context.scope.get()
	}

	@Test
	fun `the layout can carry a shunting loop`() {
		assertThat(ShuntingLoop.compatibilityIssues(Station.from(context))).isEmpty()
	}

	@Test
	fun `the waiter has the candidates behind its forward section`() {
		val candidates =
			context
				.getRoutingServices()
				.getReservationTargetQuery()
				.findReservationTargetCandidates(semaphore("doB1"), null)
				.map { nameOf(it.separator) }

		assertThat(candidates)
			.containsExactlyInAnyOrder("B", "doB2")
	}

	@Test
	fun `a progressing train on the forward routes backs the wait`() {
		hold(MOVING, block("doA2", "doB2"), block("zB", "B"))

		assertThat(verdict().backedBy).isEqualTo(MOVING)
	}

	@Test
	fun `a progressing train at the rear of the signal does not back the wait`() {
		hold(STANDING, block("doA2", "doB2"), block("zB", "B"))
		hold(MOVING, block("vA", "doA1"))

		assertThat(verdict().backedBy).isNull()
	}

	@Test
	fun `a switch claimed by a standing train on the forward routes leaves the wait unbacked`() {
		hold(STANDING, block("Y", "zB"))
		registry.registerSwitches(STANDING, listOf(switch("Y")))
		hold(MOVING, block("doA2", "doB2"))

		assertThat(verdict().backedBy).isNull()
	}

	private fun verdict(): StallVerdict {
		val waiter = train(WAITER, stand = FrontStand.PATH_WAIT, at = semaphore("doB1"))
		val trains =
			listOf(waiter, train(STANDING, stand = FrontStand.SIGNAL), train(MOVING, stand = null, velocity = 10.0))
		return PlannedRunStallDeferral(
			hardBoundSeconds = 600.0,
			trains = { trains },
			held = { false },
			inputs = { emptyList() },
			targetQuery = context.getRoutingServices().getReservationTargetQuery(),
			discovery = ReservationTargetDiscovery(context.getRoutingServices().getTopologyNavigator(), context),
			registry = registry
		).verdict(WAITER)
	}

	private fun train(
		trainName: String,
		stand: FrontStand?,
		at: DynamicRailSemaphore? = null,
		velocity: Double = 0.0
	): Train =
		mockk<Train> {
			every { name } returns trainName
			every { terminated() } returns false
			every { frontStand } returns stand
			every { pathWaitAt } returns at
			every { getVelocity() } returns velocity
			every { isStationDwelling } returns false
			every { plannedReadySecond } returns null
		}

	private fun hold(
		trainId: String,
		vararg blocks: DynamicTrackBlock
	) {
		registry.registerAtomic(trainId, blocks.toList())
	}

	private fun semaphore(name: String): DynamicRailSemaphore =
		context.cellsOfType<DynamicRailSemaphore>().single { it.name == name }

	private fun switch(name: String): DynamicRailSwitch =
		context.cellsOfType<DynamicRailSwitch>().single { it.name == name }

	private fun block(
		first: String,
		second: String
	): DynamicTrackBlock =
		context
			.getGraph()
			.values()
			.filterIsInstance<DynamicTrackBlock>()
			.distinct()
			.single { block -> block.ends().map { nameOf(it) }.toSet() == setOf(first, second) }

	private fun nameOf(separator: Any): String =
		when (separator) {
			is DynamicRailSemaphore -> separator.name
			is DynamicRailSwitch -> separator.name
			is DynamicInOut -> separator.name
			else -> separator.toString()
		}

	private companion object {
		const val WAITER = "Train #1"
		const val STANDING = "Train #2"
		const val MOVING = "Train #3"

		private fun track(
			from: String,
			to: String,
			segments: String,
			length: String
		): String = """<SimpleTrackBlock $from $to $segments length="$length" maxSpeedfrom="24.0" maxSpeedto="24.0"/>"""

		val RING_XML =
			"""
			<?xml version="1.0"?>
			<!DOCTYPE net>
			<net X="100" Y="100">
			<InOut X="9" Y="8" SpatialType="HORIZONTAL" orientation="false" name="A"/>
			<RailSemaphore X="12" Y="8" SpatialType="HORIZONTAL" orientation="false" name="zA"/>
			<RailSwitch X="13" Y="8" SpatialType="HORIZONTAL" Type="SIMPLE_LEFT_TRUE" name="X"/>
			<RailSwitch X="15" Y="8" SpatialType="HORIZONTAL" Type="SIMPLE_RIGHT_FALSE" name="vA"/>
			<RailSemaphore X="16" Y="8" SpatialType="HORIZONTAL" orientation="true" name="doA1"/>
			<RailSemaphore X="17" Y="9" SpatialType="HORIZONTAL" orientation="true" name="doA2"/>
			<RailSemaphore X="24" Y="9" SpatialType="HORIZONTAL" orientation="false" name="doB2"/>
			<RailSemaphore X="25" Y="8" SpatialType="HORIZONTAL" orientation="false" name="doB1"/>
			<RailSwitch X="26" Y="8" SpatialType="HORIZONTAL" Type="SIMPLE_LEFT_TRUE" name="vB"/>
			<RailSwitch X="28" Y="8" SpatialType="HORIZONTAL" Type="SIMPLE_RIGHT_FALSE" name="Y"/>
			<RailSemaphore X="29" Y="8" SpatialType="HORIZONTAL" orientation="true" name="zB"/>
			<InOut X="32" Y="8" SpatialType="HORIZONTAL" orientation="true" name="B"/>
			${track("""fromX="9" fromY="8"""", """toX="12" toY="8"""", """fromSegment="F" toSegment="A"""", "100.0")}
			${track("""fromX="12" fromY="8"""", """toX="13" toY="8"""", """fromSegment="F" toSegment="A"""", "5.0")}
			${track("""fromX="13" fromY="8"""", """toX="15" toY="8"""", """fromSegment="F" toSegment="A"""", "5.0")}
			${track("""fromX="15" fromY="8"""", """toX="16" toY="8"""", """fromSegment="F" toSegment="A"""", "5.0")}
			${track("""fromX="16" fromY="8"""", """toX="25" toY="8"""", """fromSegment="F" toSegment="A"""", "100.0")}
			${track("""fromX="17" fromY="9"""", """toX="15" toY="8"""", """fromSegment="A" toSegment="G"""", "100.0")}
			${track("""fromX="17" fromY="9"""", """toX="24" toY="9"""", """fromSegment="F" toSegment="A"""", "100.0")}
			${track("""fromX="24" fromY="9"""", """toX="26" toY="8"""", """fromSegment="F" toSegment="D"""", "100.0")}
			${track("""fromX="25" fromY="8"""", """toX="26" toY="8"""", """fromSegment="F" toSegment="A"""", "5.0")}
			${track("""fromX="26" fromY="8"""", """toX="28" toY="8"""", """fromSegment="F" toSegment="A"""", "5.0")}
			${track("""fromX="28" fromY="8"""", """toX="29" toY="8"""", """fromSegment="F" toSegment="A"""", "5.0")}
			${track("""fromX="29" fromY="8"""", """toX="32" toY="8"""", """fromSegment="F" toSegment="A"""", "100.0")}
			${track("""fromX="13" fromY="8"""", """toX="28" toY="8"""", """fromSegment="D" toSegment="G"""", "300.0")}
			</net>
			""".trimIndent()
	}
}
