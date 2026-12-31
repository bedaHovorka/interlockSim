/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.11 (#1466): an over-budget route search is not "every path blocked".
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.exceptions.RouteSearchBudgetExceededException
import cz.vutbr.fit.interlockSim.pathfinding.DefaultRouteFinder
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The availability probes fail fast on an over-budget switch-constrained search (Issue #1466, owner
 * ruling O8): `isPathAvailable` and `isPathToAnyNextSemaphoreAvailable` throw a
 * [RouteSearchBudgetExceededException] naming the pair and the budget, where they used to read the
 * empty answer as "every path blocked". `reservePath` answers its own reason since Issue #1464,
 * [PathReservationService.ReservationResult.RouteSearchInconclusive], where it answered `NoPathExists`.
 */
class OverBudgetProbeTest : CommonKoinTestBase() {
	private companion object {
		/** A budget no search of the vyhybna InOuts completes within: the start node alone uses it up. */
		const val TINY_BUDGET: Int = 1
	}

	private fun context(): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()

	/** A service whose every search, the InOut route finder's included, runs over [navigator]. */
	private fun serviceOver(
		ctx: DefaultSimulationContext,
		navigator: DefaultTopologyNavigator
	): DefaultPathReservationService =
		DefaultPathReservationService(
			navigator,
			ctx,
			ctx.scope.get(),
			ctx.scope.get(),
			DefaultRouteFinder(navigator)
		)

	@Test
	fun isPathAvailableOverBudgetFailsFastNamingThePairAndTheBudget() {
		val ctx = context()
		val (from, to) = ctx.getInOuts().toList()
		val service = serviceOver(ctx, DefaultTopologyNavigator(ctx, routeNodeBudget = TINY_BUDGET))

		val thrown =
			assertFailure { service.isPathAvailable(from, to) }
				.isInstanceOf(RouteSearchBudgetExceededException::class)

		thrown.prop(RouteSearchBudgetExceededException::start).isEqualTo(from.name)
		thrown.prop(RouteSearchBudgetExceededException::target).isEqualTo(to.name)
		thrown.prop(RouteSearchBudgetExceededException::nodeBudget).isEqualTo(TINY_BUDGET)
	}

	@Test
	fun isPathToAnyNextSemaphoreAvailableOverBudgetFailsFast() {
		val ctx = context()
		val from = ctx.getInOuts().first()
		val navigator = DefaultTopologyNavigator(ctx, routeNodeBudget = TINY_BUDGET)
		val service = serviceOver(ctx, navigator)
		val next = navigator.getNextTrackSection(from, null)

		val thrown =
			assertFailure { service.isPathToAnyNextSemaphoreAvailable(from, next) }
				.isInstanceOf(RouteSearchBudgetExceededException::class)

		thrown.prop(RouteSearchBudgetExceededException::start).isEqualTo(from.name)
		thrown.prop(RouteSearchBudgetExceededException::nodeBudget).isEqualTo(TINY_BUDGET)
	}

	@Test
	fun findReservationTargetCandidatesOverBudgetIsEmptyAndDoesNotThrow() {
		// The candidate query is an observation, not a probe: its discovery drops an over-budget target
		// (fail-closed), so the dispatcher sees no candidate and the run goes on.
		val ctx = context()
		val from = ctx.getInOuts().first()
		val service = serviceOver(ctx, DefaultTopologyNavigator(ctx, routeNodeBudget = TINY_BUDGET))

		assertThat(service.findReservationTargetCandidates(from, ownerTrainId = null), name = "candidates over budget")
			.isEmpty()
	}

	@Test
	fun evaluatedTargetsOutsideTheProbesReadOverBudgetAsUnavailable() {
		// Only the two probes fail fast; a target evaluated for the candidate query keeps the
		// fail-closed reading, so the query cannot start throwing if its discovery ever keeps a target.
		val ctx = context()
		val (from, to) = ctx.getInOuts().toList()
		val navigator = DefaultTopologyNavigator(ctx, routeNodeBudget = TINY_BUDGET)
		val next = checkNotNull(navigator.getNextTrackSection(from, null))
		val discovery = ReservationTargetDiscovery(navigator, ctx)

		val evaluated =
			discovery.evaluateTargets(from, next, listOf(to), failFastOverBudget = false) { true }.toList()

		assertThat(evaluated.map { it.available }, name = "availability over budget").isEqualTo(listOf(false))
	}

	@Test
	fun reservePathOverBudgetAnswersRouteSearchInconclusive() {
		// Issue #1464: its own reason, not the answer of a pair without a route. An InOut origin has no
		// facing signals to offer as a shorter hop.
		val ctx = context()
		val (from, to) = ctx.getInOuts().toList()
		val service = serviceOver(ctx, DefaultTopologyNavigator(ctx, routeNodeBudget = TINY_BUDGET))

		val result = service.reservePath("T1", from, to)

		assertThat(result, name = "reservePath over budget")
			.isInstanceOf(PathReservationService.ReservationResult.RouteSearchInconclusive::class)
			.prop(PathReservationService.ReservationResult.RouteSearchInconclusive::alternatives)
			.isEmpty()
		assertThat(
			(result as PathReservationService.ReservationResult.RouteSearchInconclusive).nodeBudget,
			name = "budget"
		).isEqualTo(TINY_BUDGET)
	}

	@Test
	fun withinTheDefaultBudgetTheProbesAnswer() {
		val ctx = context()
		val from = ctx.getInOuts().first()
		val to = ctx.getInOuts().last()
		val navigator = DefaultTopologyNavigator(ctx)
		val service = serviceOver(ctx, navigator)

		assertThat(service.isPathAvailable(from, to), name = "isPathAvailable on a free network").isTrue()
		assertThat(
			service.isPathToAnyNextSemaphoreAvailable(from, navigator.getNextTrackSection(from, null)),
			name = "isPathToAnyNextSemaphoreAvailable on a free network"
		).isTrue()
	}
}
