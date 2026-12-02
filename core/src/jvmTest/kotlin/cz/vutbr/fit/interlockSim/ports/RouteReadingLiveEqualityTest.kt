/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.PlanningSnapshotLiveComparator
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.runSampled
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * Issue #1469 (#1467 spec §7): every [RouteReading] and [SignalClearanceReading] of the published
 * snapshot equals the live route records ([PathReservationRegistry.heldRoutes]) and the live
 * `PathReservationService.signalClearedFor` at the same tick, plus the ruling's independent checks
 * (the route sets of a train partition its holding, every route block is owned by its train, `entered`
 * equals live occupancy, every clearance is an allowing aspect of the same snapshot).
 *
 * [PlanningSnapshotLiveComparator] is installed last, around the test's own listener and the
 * dispatcher's, so it runs first after publication (spec rule P3).
 *
 * Besides a plain two-train run, the comparison runs after the two route shrinkers the issue names: a
 * partial release (`releaseRouteDetailed` of a train on its route with a reserved tail) and a
 * reservation expiry (a phantom route nobody enters, released by the kernel expiry after its TTL).
 */
class RouteReadingLiveEqualityTest : KoinTestBase() {
	/** Hooks the test runs inside the compared listener, after the comparison of the tick. */
	private class Run(
		val context: DefaultSimulationContext,
		val loop: ShuntingLoop,
		val comparator: PlanningSnapshotLiveComparator
	) {
		val registry: PathReservationRegistry get() = context.scope.get()
	}

	private fun runAndCompare(
		xml: String,
		trains: Int,
		maxConcurrent: Int?,
		switchLegalPairsOnly: Boolean,
		beforeRun: (DefaultSimulationContext) -> Unit = {},
		onStep: (Run) -> Unit = {}
	): Run {
		val ctx: DefaultSimulationContext = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		ctx.getInOuts() // initialize dynamic wrappers
		beforeRun(ctx)
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				maxConcurrentTrains = maxConcurrent,
				seed = SEED,
				maxTrains = trains,
				switchLegalPairsOnly = switchLegalPairsOnly
			)
		wireSynchronousDispatcher(ctx, loop)
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		val comparator = PlanningSnapshotLiveComparator(ctx, loop)
		val run = Run(ctx, loop, comparator)
		loop.controlStepListener =
			comparator.wrap(
				ControlStepListener {
					onStep(run)
					dispatcherStep.onControlStep()
				}
			)
		ctx.setMainProcess(loop)
		runSampled(ctx) { }

		assertThat(comparator.mismatches, name = "route / clearance snapshot vs live mismatches").isEmpty()
		assertThat(comparator.comparedTicks, name = "compared ticks").isGreaterThan(0)
		return run
	}

	private fun assertNonVacuous(comparator: PlanningSnapshotLiveComparator) {
		assertThat(comparator.twoTrainRouteTicks, name = "ticks where two trains hold routes").isGreaterThan(0)
		assertThat(comparator.comparedRouteReadings, name = "route readings").isGreaterThan(0)
		assertThat(comparator.enteredRouteReadings, name = "entered route readings").isGreaterThan(0)
		assertThat(comparator.unenteredRouteReadings, name = "un-entered route readings").isGreaterThan(0)
		assertThat(comparator.comparedClearanceReadings, name = "signal clearance readings").isGreaterThan(0)
	}

	@Test
	fun cervenyUjezdRoutesAndSignalClearancesEqualLiveStateAtEveryTick() {
		val run = runAndCompare(NetworkResources.CERVENY_UJEZD_XML, CU_TRAINS, null, switchLegalPairsOnly = false)

		assertNonVacuous(run.comparator)
	}

	/**
	 * A partial release of a train standing on its holding with a reserved tail ahead. On Červený Újezd
	 * the cut lands at a route boundary (a cut inside a route would end at a switch and is refused,
	 * #1258), so the release frees whole un-entered routes: the train's surviving routes must keep their
	 * ids, and the comparison must keep holding at the ticks after it.
	 */
	@Test
	fun cervenyUjezdAfterAPartialRelease() {
		var releasedAtTick = -1
		var attempts = 0
		val outcomes = mutableListOf<String>()
		val run =
			runAndCompare(NetworkResources.CERVENY_UJEZD_XML, CU_TRAINS, null, switchLegalPairsOnly = false) { r ->
				if (releasedAtTick >= 0 || attempts >= MAX_RELEASE_ATTEMPTS) return@runAndCompare
				val train = trainOnItsHoldingWithAReservedTail(r.registry) ?: return@runAndCompare
				val before = r.registry.heldRoutes().filter { it.trainId == train }
				val heldBefore = r.registry.getBlocks(train).size
				val release = DefaultNetworkActuatorPort(r.context).releaseRouteDetailed(train)
				// A refused release (#1258) changed nothing and is retried at a later tick; only the others count.
				if (release.refused != null) return@runAndCompare
				attempts++
				val after = r.registry.heldRoutes().filter { it.trainId == train }
				outcomes += "$train: routes ${before.map { it.id to it.blocks.size }} -> ${after.map { it.id to it.blocks.size }}"
				val freedSome = r.registry.getBlocks(train).size < heldBefore
				val beforeById = before.associateBy { it.id }
				val keptIds =
					after.isNotEmpty() &&
						after.all { route -> beforeById[route.id]?.blocks?.containsAll(route.blocks) == true }
				if (freedSome && keptIds) releasedAtTick = r.comparator.comparedTicks
			}

		assertThat(releasedAtTick, name = "a partial release kept the surviving routes' ids ($attempts tries: $outcomes)")
			.isGreaterThanOrEqualTo(0)
		assertThat(run.comparator.comparedTicks - releasedAtTick, name = "ticks compared after the partial release")
			.isGreaterThanOrEqualTo(1)
	}

	/** A train that stands on a block it holds and also holds an un-entered RESERVED block. */
	private fun trainOnItsHoldingWithAReservedTail(registry: PathReservationRegistry): String? =
		registry.heldRoutes().map { it.trainId }.distinct().firstOrNull { train ->
			val held = registry.getBlocks(train)
			held.any { it.occupant != null } &&
				held.any { it.occupant == null && it.getState() == TrackFacility.State.RESERVED }
		}

	@Test
	fun cervenyUjezdAfterAnExpiry() {
		var phantomRouteSeen = false
		var ticksAfterExpiry = 0
		val run =
			runAndCompare(
				NetworkResources.CERVENY_UJEZD_XML,
				CU_TRAINS,
				null,
				switchLegalPairsOnly = false,
				beforeRun = ::grantPhantomRoute
			) { r ->
				val phantomRoutes =
					r.loop
						.latestDispatchLoopSnapshot()
						.snapshot.routes
						.filter { it.trainId == PHANTOM }
				if (phantomRoutes.isNotEmpty()) phantomRouteSeen = true
				if (phantomRouteSeen && phantomRoutes.isEmpty()) ticksAfterExpiry++
			}

		val expiry = (run.context.getRoutingServices().getPathReservationService() as DefaultPathReservationService).expiry
		assertThat(expiry.expiredHoldingCount, name = "ReservationExpired (whole holding) count").isGreaterThan(0)
		assertThat(phantomRouteSeen, name = "the phantom route was in a snapshot").isTrue()
		assertThat(ticksAfterExpiry, name = "ticks compared after the expiry").isGreaterThanOrEqualTo(1)
	}

	/** A route granted to a train that never exists, so nothing enters it and the kernel expiry frees it. */
	private fun grantPhantomRoute(context: DefaultSimulationContext) {
		val start: DynamicPathSeparator = context.toDynamic(context.getInOuts().single { it.name == PHANTOM_START })
		assertReservationSuccess(context.getRoutingServices().getPathReservationService().reservePathToAny(PHANTOM, start))
	}

	@Test
	@Tag("integration-test")
	fun prahaRoutesAndSignalClearancesEqualLiveStateAtEveryTick() {
		val run =
			runAndCompare(
				NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML,
				trains = 4,
				maxConcurrent = 4,
				switchLegalPairsOnly = true
			)

		assertNonVacuous(run.comparator)
	}

	private companion object {
		const val END_TIME: Long = 600L
		const val SEED: Long = 1469L
		const val CU_TRAINS = 3
		const val MAX_RELEASE_ATTEMPTS = 50
		const val PHANTOM = "phantom"
		const val PHANTOM_START = "east_exit_1"
	}
}
