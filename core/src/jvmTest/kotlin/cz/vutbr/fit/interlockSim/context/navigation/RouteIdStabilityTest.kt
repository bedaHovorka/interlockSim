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
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RouteFinder
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch.Conf
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.paths.PathInfo
import cz.vutbr.fit.interlockSim.objects.paths.PathInfoBuilder
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.runSampled
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Route id stability (Issue #1469, ruling R1 and R4): one id per successful commit, issued in grant
 * order; a try that ends as a refusal or a rollback uses no id; the already-owned branch opens no
 * route; and over a Červený Újezd run an id keeps its owner and ends for its whole life, is never
 * reused, and is the same on a replay with the same seed.
 *
 * The kernel cases run on `vyhybna.xml` (the [CandidateCommitterTest] scaffolds); the run cases parse
 * Červený Újezd on their own. The bypass rollback's withdraw needs `parallel-routes.xml` and is pinned
 * in `BypassRollbackSignalResetTest.bypassRollbackWithdrawsItsId`.
 */
class RouteIdStabilityTest : PathReservationServiceTestBase() {
	private lateinit var zA: DynamicRailSemaphore
	private lateinit var doA1: DynamicRailSemaphore
	private lateinit var doB1: DynamicRailSemaphore
	private lateinit var vA: DynamicRailSwitch
	private lateinit var inOutA: DynamicPathSeparator
	private lateinit var inOutB: DynamicPathSeparator

	@BeforeEach
	fun resolveSeparators() {
		zA = findSemaphoreByName("zA")
		doA1 = findSemaphoreByName("doA1")
		doB1 = findSemaphoreByName("doB1")
		vA = findSwitchByName("vA")
		inOutA = inOutNamed("A")
		inOutB = inOutNamed("B")
		if (vA.conf != Conf.MAIN) vA.changeConf()
	}

	private fun success(
		result: PathReservationService.ReservationResult
	): PathReservationService.ReservationResult.Success = assertReservationSuccess(result)

	/** The id the next successful commit gets: probed on a block nobody holds, then withdrawn again. */
	private fun nextIssuedId(): Long {
		val probeBlock =
			simulationContext
				.getGraph()
				.values()
				.filterIsInstance<DynamicTrackBlock>()
				.first { registry.getOwner(it) == null }
		registry.registerAtomic(PROBE, listOf(probeBlock))
		val id = registry.openRoute(PROBE, inOutB, inOutB, listOf(probeBlock))
		registry.withdrawRoute(id)
		registry.unregister(PROBE)
		return id
	}

	private fun candidate(
		trainId: String,
		start: DynamicPathSeparator,
		target: DynamicPathSeparator
	): CandidateRequest {
		val path = navigator.findAllTopologicalPaths(start, target, DEFAULT_MAX_PATH_DEPTH).first()
		val blocks = extractUniqueBlocks(path)
		return CandidateRequest(trainId, start, target, path, blocks, blocks.excludingOwnedBy(trainId), 0)
	}

	// ── Kernel cases ──

	@Test
	fun oneIdPerSuccessfulCommit() {
		val first = success(service.reservePath("t1", zA, doB1))
		val extension = success(service.reservePath("t1", zA, inOutB))

		assertThat(listOf(first.routeId, extension.routeId)).containsExactly(1L, 2L)
		val (r1, r2) = registry.heldRoutes()
		assertThat(r1.blocks.toSet()).isEqualTo(first.reservedBlocks.toSet())
		assertThat(r2.blocks.toSet()).isEqualTo(extension.reservedBlocks.toSet() - first.reservedBlocks.toSet())
		assertThat(r2.from, name = "the extension starts where the first route ends").isSameInstanceAs(r1.to)
		assertThat(r1.from).isSameInstanceAs(zA)
		assertThat(r2.to).isSameInstanceAs(inOutB)
	}

	@Test
	fun registryConflictUsesNoId() {
		success(service.reservePath("t1", zA, doB1))
		val committer = (service as DefaultPathReservationService).candidateCommitter
		val request = candidate("t1", zA, inOutB)
		registry.registerAtomic("other", listOf(request.forwardBlocks.last()))
		assertThat(committer.tryAtomicReservation("t1", zA, request.forwardBlocks)).isNull()

		val (_, outcome) = committer.registerAndFinalizeCandidate(request, GeometricFailures())

		assertThat(outcome).isNotNull().isInstanceOf<PathReservationService.ReservationResult.Conflict>()
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L)
		assertThat(nextIssuedId()).isEqualTo(2L)
	}

	@Test
	fun unconfigurableSwitchUsesNoId() {
		// Another train owns vA and holds a block it bounds, off this route, so its claim is not stale: the
		// switch configurator refuses the candidate (Issue #1076) before it commits.
		val routeBlocks = candidate("t1", zA, doB1).blocks.toSet()
		val otherSide =
			simulationContext
				.getGraph()
				.values()
				.filterIsInstance<DynamicTrackBlock>()
				.first { block -> block !in routeBlocks && block.ends().any { it === vA } }
		registry.registerAtomic("other", listOf(otherSide))
		registry.registerSwitches("other", listOf(vA))

		val result = service.reservePath("t1", zA, doB1)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.AllPathsBlocked>()
		assertThat(registry.heldRoutes()).isEmpty()
		assertThat(nextIssuedId()).isEqualTo(1L)
	}

	/** Forwards every call to [real], except that the signal of [faultOn] is written and then throws. */
	private class PartialWriteFaultEnvironment(
		private val real: SimulationContext,
		private val faultOn: DynamicRailSemaphore
	) : SimulationContext by real {
		override fun configureSemaphoreSignal(
			semaphore: DynamicRailSemaphore,
			firstBlock: DynamicTrackBlock,
			allowedSpeed: Double?
		) {
			real.configureSemaphoreSignal(semaphore, firstBlock, allowedSpeed)
			if (semaphore === faultOn) throw SimulationException("injected signal-config failure for ${semaphore.name}")
		}
	}

	@Test
	fun failedStartSignalUsesNoId() {
		val faulty =
			DefaultPathReservationService(
				navigator,
				PartialWriteFaultEnvironment(simulationContext, doA1),
				registry,
				simulationContext.scope.get<PathInfoBuilder>(),
				simulationContext.scope.get<RouteFinder>()
			)

		val result = faulty.reservePath("faultTrain", doA1, inOutA, maxDepth = 4)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.AllPathsBlocked>()
		assertThat(registry.heldRoutes()).isEmpty()
		assertThat(nextIssuedId()).isEqualTo(1L)
	}

	@Test
	fun mergeAbortUsesNoId() {
		val spyRegistry = spyk(registry)
		every { spyRegistry.registerPathInfo(any(), any()) } answers {
			PathReservationRegistry.MergeOutcome.Aborted(secondArg<PathInfo>(), "unit-test forced abort")
		}
		val aborting =
			DefaultPathReservationService(
				navigator = navigator,
				environment = environment,
				registry = spyRegistry,
				pathInfoBuilder = simulationContext.scope.get(),
				routeFinder = simulationContext.scope.get<RouteFinder>()
			)

		val result = aborting.reservePath("t1", zA, doB1)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.AllPathsBlocked>()
		assertThat(registry.heldRoutes()).isEmpty()
		assertThat(nextIssuedId()).isEqualTo(1L)
	}

	@Test
	fun failedTriesOfReservePathToAnyTargetsUseNoId() {
		// t1 takes the first route out of zA; t2 then tries every target from zA and is refused or served.
		// Either way, the ids of the successes are gap-free in grant order.
		val results =
			listOf(
				service.reservePathToAny("t1", zA),
				service.reservePathToAny("t2", zA),
				service.reservePathToAny("t3", doA1),
				service.reservePathToAny("t4", zA)
			)

		val ids = results.filterIsInstance<PathReservationService.ReservationResult.Success>().mapNotNull { it.routeId }
		assertThat(ids, name = "ids of the successful tries").isNotEmpty()
		assertThat(ids).isEqualTo((1L..ids.size.toLong()).toList())
		assertThat(nextIssuedId()).isEqualTo(ids.size + 1L)
	}

	@Test
	fun alreadyOwnedSuccessAssignsNoIdAndKeepsTheRoute() {
		val first = success(service.reservePath("t1", zA, doB1))
		val before = registry.heldRoutes()

		val again = success(service.reservePath("t1", zA, doB1))

		assertThat(again.routeId).isNull()
		assertThat(first.routeId).isEqualTo(1L)
		assertThat(registry.heldRoutes()).isEqualTo(before)
		assertThat(nextIssuedId()).isEqualTo(2L)
	}

	// ── Run cases (Červený Újezd) ──

	/** Per tick, the published route readings of one Červený Újezd run. */
	private fun routeTicks(seed: Long): List<List<RouteReading>> {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.CERVENY_UJEZD_XML, getKoin().get()).tracked()
		ctx.getInOuts()
		val loop = ShuntingLoop(ctx, END_TIME, maxConcurrentTrains = null, seed = seed, maxTrains = CU_TRAINS)
		wireSynchronousDispatcher(ctx, loop)
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		val ticks = mutableListOf<List<RouteReading>>()
		loop.controlStepListener =
			ControlStepListener {
				ticks += loop.latestDispatchLoopSnapshot().snapshot.routes
				dispatcherStep.onControlStep()
			}
		ctx.setMainProcess(loop)
		runSampled(ctx) { }
		return ticks
	}

	@Test
	fun routeIdStaysTheSameOverEveryControlStepOfItsLife() {
		val ticks = routeTicks(SEED)
		var previous = emptyMap<String, RouteReading>()
		var followed = 0
		var shrunkKeepingId = 0
		for ((tick, routes) in ticks.withIndex()) {
			for (route in routes) {
				val before = previous[route.routeId] ?: continue
				followed++
				assertThat(Triple(route.trainId, route.fromName, route.toName), name = "tick $tick ${route.routeId}")
					.isEqualTo(Triple(before.trainId, before.fromName, before.toName))
				assertThat(before.sectionIds.containsAll(route.sectionIds), name = "tick $tick ${route.routeId} shrinks only")
					.isEqualTo(true)
				assertThat(route.sectionIds, name = "tick $tick ${route.routeId} keeps path order")
					.isEqualTo(before.sectionIds.filter { it in route.sectionIds })
				if (route.sectionIds.size < before.sectionIds.size) shrunkKeepingId++
				if (before.entered) assertThat(route.entered, name = "tick $tick ${route.routeId} entered latch").isEqualTo(true)
			}
			previous = routes.associateBy { it.routeId }
		}
		assertThat(followed, name = "route readings followed from one tick to the next").isGreaterThan(0)
		assertThat(shrunkKeepingId, name = "readings of a route that lost sections but kept its id").isGreaterThan(0)
	}

	@Test
	fun routeIdIsNeverReusedInTheRun() {
		val ticks = routeTicks(SEED)
		val dead = mutableSetOf<String>()
		var newest = 0L
		var live = emptySet<String>()
		for ((tick, routes) in ticks.withIndex()) {
			val ids = routes.map { it.routeId }
			val now = ids.toSet()
			dead += live - now
			assertThat(ids.filter { it in dead }, name = "tick $tick: dead ids reappearing").isEmpty()
			val numbers = ids.map { checkNotNull(it.removePrefix("R").toLongOrNull()) }
			assertThat(numbers, name = "tick $tick: ids in grant order").isEqualTo(numbers.sorted())
			val fresh = numbers.filter { "R$it" !in live }
			fresh.forEach { id ->
				assertThat(id, name = "tick $tick: a new id is above every earlier one").isGreaterThan(newest)
			}
			newest = maxOf(newest, numbers.maxOrNull() ?: 0L)
			live = now
		}
		assertThat(dead.size, name = "routes that ended during the run").isGreaterThan(0)
	}

	@Test
	fun sameIdsOnReplay() {
		// Train names carry a JVM-wide counter, so each run's trains are named by their order of appearance.
		fun key(ticks: List<List<RouteReading>>): List<List<List<String>>> {
			val trainOrder = ticks.flatten().map { it.trainId }.distinct()
			return ticks.map { routes ->
				routes.map { listOf(it.routeId, "T${trainOrder.indexOf(it.trainId)}", it.fromName, it.toName) }
			}
		}

		val first = routeTicks(SEED)
		val replay = routeTicks(SEED)

		assertThat(first.flatten(), name = "route readings of the run").isNotEmpty()
		assertThat(key(replay)).isEqualTo(key(first))
	}

	private companion object {
		const val PROBE = "probe"
		const val END_TIME: Long = 600L
		const val SEED: Long = 1469L
		const val CU_TRAINS = 3
	}
}
