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
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * The verdict of [LoopStallDeferral] backs a wait only over a route that leaves through the forward section of the
 * signal the train waits at and ends facing the train (Issue #1986, the rule of Issue #1922).
 *
 * The layout is the resource [NetworkResources.FORWARD_ROUTE_RING_XML]: vyhybna with one signal-free closing
 * track between two new switches: `X` (between `zA` and `vA`) and `Y` (between `vB` and `zB`). The waiter stands
 * at `doB1`. Its forward routes go over `vB` to `B` and, round the closing track, to `doB2`. A second way to
 * `doB2` leaves `doB1` at its rear (over `k1`, `doA1`, `vA`, `X`, `Y`, `vB`).
 *
 * The fixture's targets are all reached facing, so the facing half of the rule is pinned transitively here;
 * the direct pin stands in the tests of the #1922 rule on `isDrivableRoute`.
 *
 * ```
 *                  doA1 --------k1-------- doB1
 *   A -- zA -- X -- vA                      vB -- Y -- zB -- B
 *               \    doA2 ------k2------ doB2     /
 *                \_______________________________/
 * ```
 */
@DisplayName("Stall deferral reads only the forward routes (Issue #1986)")
class LoopStallDeferralForwardRouteTest : KoinTestBase() {
	private lateinit var context: DefaultSimulationContext
	private lateinit var registry: PathReservationRegistry

	@BeforeEach
	fun load() {
		context = CommonTestFixtures.parseSimulationContext(NetworkResources.FORWARD_ROUTE_RING_XML, get()).tracked()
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
		return LoopStallDeferral(
			trains = { trains },
			holds = { null },
			inputs = { emptyList() },
			targetQuery = context.getRoutingServices().getReservationTargetQuery(),
			discovery = ReservationTargetDiscovery(context.getRoutingServices().getTopologyNavigator(), context),
			navigation = context.getRoutingServices().getTrainNavigationService(),
			registry = registry
		).picture().verdictOf(WAITER)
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
			every { standsAt } returns at
			every { getVelocity() } returns velocity
			every { isStationDwelling } returns false
			every { plannedReadySecond } returns null
			every { awaitsPlannedDeparture } returns false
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
	}
}
