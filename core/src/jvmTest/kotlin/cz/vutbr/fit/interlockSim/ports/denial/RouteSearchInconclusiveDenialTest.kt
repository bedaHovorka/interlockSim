/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): an over-budget route search is its own denial, ROUTE_SEARCH_INCONCLUSIVE.
 * PR #1552 review: the same outcome through a delegating navigator wrapping the budgeted one.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.ksimulantenbande.kdisco.SimulationEvent
import cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.DefaultTopologyNavigator
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetDiscovery
import cz.vutbr.fit.interlockSim.context.navigation.SwitchConstrainedRouteSearchProvider
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.pathfinding.DefaultRouteFinder
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The bounded route search stops at its node budget; `reservePath` used to report that as
 * `NoPathExists`, a claim that the topology holds no path. Since Issue #1464 the port answers
 * [RouteRequestResult.RouteSearchInconclusive] with code `ROUTE_SEARCH_INCONCLUSIVE` (NEVER), and for a
 * semaphore origin the alternatives are the signals facing the train (a shorter hop).
 *
 * The classification reads the navigator's cached search after zero candidates, so it adds no search:
 * once the alternatives' own searches are warm, the refused request enumerates its pair exactly once
 * and announces exactly one budget event.
 *
 * The over-budget outcome must survive delegation: a navigator that wraps a budgeted one and forwards
 * the search to it answers `RouteSearchInconclusive` over it, exactly like the direct navigator
 * ([aWrappedNavigatorIsInconclusiveOverBudget]). The plain double that carries no provider stays on the
 * dispatch's fallback arm: it reads the wrapped navigator's own list, so a normal request over it is
 * still granted ([aPlainNavigatorWithoutTheProviderResolvesTheRealAnswers], PR #1552 review).
 */
class RouteSearchInconclusiveDenialTest : DenialThroughPortTestBase() {
	private companion object {
		/**
		 * On vyhybna the `zA -> B` search needs 13 nodes (it stops at the budget), while `zA -> doB1` and `zA -> doB2` (the hops
		 * to the signals facing the train from `zA`) expand 10: this budget stops only the long request.
		 */
		const val BETWEEN_HOP_AND_REQUEST: Int = 12

		/** A budget no InOut-to-InOut search of vyhybna completes within. */
		const val TINY_BUDGET: Int = 1
	}

	/** A service whose every search, the InOut route finder's included, runs over [navigator]. */
	private fun serviceOver(navigator: TopologyNavigator): DefaultPathReservationService =
		DefaultPathReservationService(navigator, simulationContext, registry, pathInfoBuilder, DefaultRouteFinder(navigator))

	/** Runs [body] inside a kDisco process and returns the budget events it announced. */
	private fun budgetEventsOf(body: () -> Unit): List<RunAccountingEvent.RouteSearchBudgetExceeded> {
		val announced = mutableListOf<RunAccountingEvent.RouteSearchBudgetExceeded>()
		val caller =
			object : Process() {
				override suspend fun actions() = body()
			}
		runBlocking {
			val simulation = Simulation.create { Process.activate(caller) }
			simulation.onEvent { event ->
				val payload = (event as? SimulationEvent.Custom)?.payload
				if (payload is RunAccountingEvent.RouteSearchBudgetExceeded) announced += payload
			}
			simulation.run(1.0)
		}
		return announced
	}

	@Test
	fun anOverBudgetSignalRequestIsInconclusiveWithTheFacingSignalsAsAlternatives() {
		val navigator = DefaultTopologyNavigator(simulationContext, routeNodeBudget = BETWEEN_HOP_AND_REQUEST)
		val actuator = port(serviceOver(navigator))

		val result = actuator.requestRoute("T1", "zA", "B")

		assertThat(result).isInstanceOf(RouteRequestResult.RouteSearchInconclusive::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.ROUTE_SEARCH_INCONCLUSIVE)
		assertThat(denial.denialClass).isEqualTo(DenialClass.NEVER)
		assertThat(denial.alternatives, name = "the signals facing the train from zA").isEqualTo(listOf("doB1", "doB2"))
		assertThat(denial.detail).isEqualTo(
			"Route search zA → B stopped after 12 expanded nodes (budget 12); no answer about the pair"
		)
	}

	@Test
	fun theClassificationAddsNoSearch() {
		val navigator = DefaultTopologyNavigator(simulationContext, routeNodeBudget = BETWEEN_HOP_AND_REQUEST)
		val actuator = port(serviceOver(navigator))
		// Warm the alternatives' hop searches, so what is left to count is the request's own pair.
		val discovery = ReservationTargetDiscovery(navigator, simulationContext)
		val zA = findSemaphoreByName("zA")
		val (dynamicStart, next) = checkNotNull(discovery.resolveForwardSection(zA, "test", warnOnMiss = false))
		discovery.findNextSemaphoresVia(dynamicStart, next)
		val enumerationsBefore = navigator.routeEnumerationCount

		val results = mutableListOf<RouteRequestResult>()
		val events = budgetEventsOf { results += actuator.requestRoute("T1", "zA", "B") }

		assertThat(results.single()).isInstanceOf(RouteRequestResult.RouteSearchInconclusive::class)
		assertThat(navigator.routeEnumerationCount - enumerationsBefore, name = "enumerations of the request")
			.isEqualTo(1)
		assertThat(events.size, name = "budget events of the request").isEqualTo(1)
	}

	@Test
	fun anOverBudgetInOutRequestIsInconclusiveWithoutAlternatives() {
		val navigator = DefaultTopologyNavigator(simulationContext, routeNodeBudget = TINY_BUDGET)
		val actuator = port(serviceOver(navigator))

		val result = actuator.requestRoute("T1", "A", "B")

		assertThat(result).isInstanceOf(RouteRequestResult.RouteSearchInconclusive::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.ROUTE_SEARCH_INCONCLUSIVE)
		assertThat(denial.alternatives, name = "an InOut origin has no facing signals").isEqualTo(emptyList())
	}

	/**
	 * A delegating navigator wrapping a small-budget one must not read as one without a budget (Copilot
	 * thread PRRT_kwDOQyJ9Cc6-alO5): the search the wrapped navigator ran stops at its budget as before,
	 * and the classification over zero candidates reads that structured outcome, so the port answers
	 * [RouteRequestResult.RouteSearchInconclusive] with the facing signals, exactly like the direct
	 * navigator's request above -- not `NoPathExists`, which claims the topology holds no route.
	 */
	@Test
	fun aWrappedNavigatorIsInconclusiveOverBudget() {
		val navigator =
			WrappedNavigator(DefaultTopologyNavigator(simulationContext, routeNodeBudget = BETWEEN_HOP_AND_REQUEST))
		val actuator = port(serviceOver(navigator))

		val result = actuator.requestRoute("T1", "zA", "B")

		assertThat(result).isInstanceOf(RouteRequestResult.RouteSearchInconclusive::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.ROUTE_SEARCH_INCONCLUSIVE)
		assertThat(denial.denialClass).isEqualTo(DenialClass.NEVER)
		assertThat(denial.alternatives, name = "the signals facing the train from zA").isEqualTo(listOf("doB1", "doB2"))
		assertThat(denial.detail).isEqualTo(
			"Route search zA → B stopped after 12 expanded nodes (budget 12); no answer about the pair"
		)
	}

	/**
	 * The fallback arm of the route-search dispatch, positively pinned (PR #1552 review, TS1): a
	 * delegating navigator that does NOT carry [SwitchConstrainedRouteSearchProvider] (any test double's
	 * shape) still resolves the real navigator's answers. The availability probe reads its
	 * [TopologyNavigator.findAllSwitchConstrainedPaths] list wrapped as one completed search, and the
	 * request is granted over it, never refused as inconclusive or as no-route-exists.
	 */
	@Test
	fun aPlainNavigatorWithoutTheProviderResolvesTheRealAnswers() {
		val navigator = PlainNavigator(DefaultTopologyNavigator(simulationContext))
		val actuator = port(serviceOver(navigator))

		val result = actuator.requestRoute("T1", "zA", "doB1")

		assertThat(result).isInstanceOf(RouteRequestResult.Reserved::class)
	}

	/**
	 * A [TopologyNavigator] that forwards everything to [real] and carries NO search capability
	 * ([SwitchConstrainedRouteSearchProvider] is deliberately absent): the plain delegating double of the
	 * [TopologyNavigator.routeSearch] fallback arm, whose list is read as one completed search with no
	 * budget of its own -- the documented fallback for doubles like the base's [RecordingNavigator].
	 */
	private class PlainNavigator(
		real: TopologyNavigator
	) : TopologyNavigator by real

	/**
	 * A [TopologyNavigator] that forwards everything to [real]: the delegating wrapper a caller wraps
	 * around a real navigator (Copilot thread PRRT_kwDOQyJ9Cc6-alO5). Not a [DefaultTopologyNavigator]
	 * itself, but it carries [SwitchConstrainedRouteSearchProvider] by delegation, so the route-search
	 * dispatch reads the wrapped navigator's structured search -- its budget semantics included --
	 * instead of falling back on its own list, which would read the wrapped over-budget search as
	 * "no route exists".
	 */
	private class WrappedNavigator(
		real: DefaultTopologyNavigator
	) : TopologyNavigator by real,
		SwitchConstrainedRouteSearchProvider by real
}
