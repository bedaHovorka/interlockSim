/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.ksimulantenbande.kdisco.SimulationEvent
import cz.vutbr.fit.interlockSim.context.NetworkState
import cz.vutbr.fit.interlockSim.context.RouteFinder
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.paths.Route
import cz.vutbr.fit.interlockSim.pathfinding.PathCostFunction
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The foreign-finder fallback of the zero-candidate classification (PR #1552 review, Copilot thread
 * PRRT_kwDOQyJ9Cc6-alOv). The classification in `DefaultPathReservationService.classifyZeroCandidates`
 * assumes the injected [RouteFinder] is backed by the service's own navigator: the wired
 * `DefaultRouteFinder` is -- it comes from the same Koin scope (one navigator, one route key) and feeds
 * its InOut candidates at [DEFAULT_MAX_PATH_DEPTH], exactly the key the verdict re-queries -- so for it
 * the re-query is a cache hit and never contradicts the empty candidate list.
 *
 * This file pins what a finder NOT backed by that navigator would cost, so drift becomes a
 * review-visible failure: zero candidates from [ForeignFinder] over an InOut pair the scope's own
 * navigator answers with paths report [PathReservationService.ReservationResult.NoPathExists] -- the
 * navigator's own verdict, whose fallback arm this is -- never `RouteSearchInconclusive` (only the
 * navigator's own budget can grade that, and its default is untouched here) and never a grant.
 */
class PathReservationForeignFinderFallbackTest : PathReservationServiceTestBase() {
	/**
	 * Zero candidates from a foreign finder over a pair the navigator itself answers with paths:
	 * `reservePath` reports the fallback arm `NoPathExists`, announces no budget event (the navigator's
	 * own enumeration completed within its default budget), and reads that answer off exactly one
	 * navigator enumeration -- the re-query's key is really the static pair at [DEFAULT_MAX_PATH_DEPTH],
	 * the cache entry [ForeignFinder]'s would-be producer would have filled. The premise read at the end
	 * is a cache hit at that same key: two reads, still one enumeration.
	 */
	@Test
	fun `zero candidates from a foreign finder over a pathed pair report the navigator's own NoPathExists`() {
		val service = serviceOverForeignFinder()
		val results = mutableListOf<PathReservationService.ReservationResult>()

		val events = budgetEventsOf { results += service.reservePath("train1", inOut1, inOut2) }

		assertThat(events, name = "budget events behind the refusal").isEmpty()
		assertThat(results.single(), name = "the InOut verdict").isEqualTo(
			PathReservationService.ReservationResult.NoPathExists
		)
		// All this must hold on the navigator's own topology view (it holds paths for the refused pair),
		// enumerated exactly once by the re-query -- the read below is that same cache entry.
		val scopeNavigator = navigator as DefaultTopologyNavigator
		assertThat(scopeNavigator.routeEnumerationCount, name = "enumerations behind the refusal").isEqualTo(1)
		assertThat(
			scopeNavigator.findAllSwitchConstrainedPaths(
				(inOut1 as DynamicInOut).staticRef,
				(inOut2 as DynamicInOut).staticRef,
				DEFAULT_MAX_PATH_DEPTH
			),
			name = "the navigator's own answer for the refused pair"
		).isNotEmpty()
		// The premise read above went through the cache: two reads of the same
		// (static pair, DEFAULT_MAX_PATH_DEPTH) key, still exactly one enumeration.
		assertThat(scopeNavigator.routeEnumerationCount, name = "enumerations after the premise read").isEqualTo(1)
	}

	/** A service with [ForeignFinder] injected; everything else stays the scope's own wiring. */
	private fun serviceOverForeignFinder(): DefaultPathReservationService =
		DefaultPathReservationService(navigator, simulationContext, registry, pathInfoBuilder, ForeignFinder())

	/**
	 * Runs [body] inside a kDisco process and returns the budget events it announced (the accounting
	 * emit is a no-op outside a run, and one must not be claimed from a run that never happened).
	 */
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

	/**
	 * A [RouteFinder] not backed by the service's navigator -- the foreign finder the ruling prices in:
	 * it answers [findRoutes] with no candidates for every pair, for its own reasons, while the InOut
	 * pair it refuses for the service holds two switch-legal routes on the scope's navigator.
	 */
	private class ForeignFinder : RouteFinder {
		override fun findRoutes(
			from: InOut,
			to: InOut,
			state: NetworkState,
			maxRoutes: Int,
			costFunction: PathCostFunction
		): List<Route> = emptyList()
	}
}
