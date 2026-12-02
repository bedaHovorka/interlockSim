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
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.ContextPropertyChangeListener
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The per-route chain release by route id (Issue #1469 PR-B, ruling R3.1; ADR part 2 §2.4): releasing
 * route Rk frees Rk and every later route of its train as one unit, or changes nothing.
 *
 * Runs on the two-switch line (`A - k1 - s1 - k2 - swX - k3 - s3 - k4 - swY - k5 - s5 - k6 - B`), where
 * three real `reservePath` commits of train1 give three routes: R1 = A→s1 (k1), R2 = s1→s3 (k2, k3) and
 * R3 = s3→B (k4..k6).
 */
class RouteChainReleaseTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	private lateinit var r1: HeldRoute
	private lateinit var r2: HeldRoute
	private lateinit var r3: HeldRoute

	/** Reserves A→s1, A→s3 and A→B for train1, one route each, and reads the three route records. */
	private fun reserveThreeRoutes() {
		val a = inOutNamed("A")
		listOf(findSemaphoreByName("s1"), findSemaphoreByName("s3"), inOutNamed("B")).forEach { target ->
			assertReservationSuccess(service.reservePath(TRAIN, a, target))
		}
		val routes = registry.heldRoutes()
		assertThat(routes.map { it.id }, "the three routes").containsExactly(1L, 2L, 3L)
		r1 = routes[0]
		r2 = routes[1]
		r3 = routes[2]
		assertThat(r1.blocks, "R1").hasSize(1)
		assertThat(r2.blocks, "R2").hasSize(2)
		assertThat(r3.blocks, "R3").hasSize(3)
		assertThat(r2.from).isSameInstanceAs(findSemaphoreByName("s1"))
		assertThat(r3.from).isSameInstanceAs(findSemaphoreByName("s3"))
	}

	private val allBlocks: List<DynamicTrackBlock> get() = r1.blocks + r2.blocks + r3.blocks

	/** train1 stands on k1, the block of R1: R1 is entered. */
	private fun enterR1(): FakeTrackOccupant = FakeTrackOccupant(TRAIN).also { r1.blocks.single().enter(it) }

	private fun aIn(): DynamicRailSemaphore = inOutNamed("A").inSemaphore

	private fun releaseChain(id: Long): RouteChainRelease = service.releaseRouteChain(id)

	@Test
	fun releasesOnlyTheChainFromTheGivenRoute() {
		reserveThreeRoutes()
		enterR1()
		// The head waits at s1 and nobody reads it any more: no approach lock on k2.
		findSemaphoreByName("s1").signal = Signal.STOP

		val result = releaseChain(r2.id)

		assertThat(result.state).isEqualTo(RouteChainState.LIVE)
		assertThat(result.chainIds).containsExactly(2L, 3L)
		assertThat(result.release.released, "the chain R2+R3").isEqualTo(r2.blocks + r3.blocks)
		assertThat(result.release.deferred).isEmpty()
		assertThat(result.release.refused).isFalse()
		assertThat(registry.getBlocks(TRAIN), "R1 stays").containsExactly(*r1.blocks.toTypedArray())
		(r2.blocks + r3.blocks).forEach { block ->
			assertThat(block.getState(), "state of $block").isEqualTo(TrackFacility.State.FREE)
			assertThat(registry.getOwner(block), "owner of $block").isNull()
		}
		assertThat(registry.getPathInfo(TRAIN)?.target, "the PathInfo ends at R2's start").isSameInstanceAs(r2.from)
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L)
	}

	@Test
	fun releasingTheFirstUnenteredRouteOfAQueuedTrainFreesTheWholeHolding() {
		reserveThreeRoutes()
		// The queued train has not read its entry aspect yet: no approach lock on k1.
		aIn().signal = Signal.STOP

		val result = releaseChain(r1.id)

		assertThat(result.state).isEqualTo(RouteChainState.LIVE)
		assertThat(result.chainIds).containsExactly(1L, 2L, 3L)
		assertThat(result.release.released.toSet()).isEqualTo(allBlocks.toSet())
		assertThat(registry.getBlocks(TRAIN)).isEmpty()
		assertThat(registry.getPathInfo(TRAIN), "the whole holding drops the PathInfo").isNull()
		assertThat(registry.getSwitches(TRAIN), "and the switch claims").isEmpty()
		assertThat(findSwitchByName("swX").locked).isFalse()
		assertThat(findSwitchByName("swY").locked).isFalse()
		assertThat(registry.heldRoutes()).isEmpty()
	}

	@Test
	fun unknownIdChangesNothing() {
		reserveThreeRoutes()
		val aspects = semaphoreAspects()

		val result = releaseChain(99L)

		assertThat(result.state).isEqualTo(RouteChainState.UNKNOWN_ROUTE)
		assertNothingChanged(result, aspects)
	}

	@Test
	fun freedIdChangesNothing() {
		reserveThreeRoutes()
		enterR1()
		findSemaphoreByName("s1").signal = Signal.STOP
		releaseChain(r2.id)
		val aspects = semaphoreAspects()
		val held = registry.getBlocks(TRAIN)

		val result = releaseChain(r3.id)

		assertThat(result.state).isEqualTo(RouteChainState.UNKNOWN_ROUTE)
		assertThat(result.chainIds).isEmpty()
		assertThat(result.release.released).isEmpty()
		assertThat(result.release.deferred).isEmpty()
		assertThat(semaphoreAspects()).isEqualTo(aspects)
		assertThat(registry.getBlocks(TRAIN)).isEqualTo(held)
	}

	@Test
	fun enteredRouteChangesNothing() {
		reserveThreeRoutes()
		enterR1()
		val aspects = semaphoreAspects()

		val result = releaseChain(r1.id)

		assertThat(result.state).isEqualTo(RouteChainState.ENTERED)
		assertThat(result.chainIds).containsExactly(1L, 2L, 3L)
		assertNothingChanged(result, aspects)
	}

	@Test
	fun untrimmableChainIsRefusedWholeAndChangesNothing() {
		// R1 = A→s1, and a second route of train1 over k4 alone that starts at s3: freeing it would leave a
		// PathInfo that ends at s1 while the route started at s3, so the cut back to s3 is impossible.
		assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s1")))
		val k4 = blockBetween("s3", "swY")
		registry.registerAtomic(TRAIN, listOf(k4))
		val gapRoute = registry.openRoute(TRAIN, findSemaphoreByName("s3"), inOutNamed("B"), listOf(k4))
		val aspects = semaphoreAspects()
		val pathInfo = registry.getPathInfo(TRAIN)
		val held = registry.getBlocks(TRAIN)

		val first = releaseChain(gapRoute)
		val retry = releaseChain(gapRoute)

		listOf(first, retry).forEach { result ->
			assertThat(result.state).isEqualTo(RouteChainState.LIVE)
			assertThat(result.chainIds).containsExactly(gapRoute)
			assertThat(result.release.refused, "the refusal flag").isTrue()
			assertThat(result.release.refusedAt, "the cut point").isSameInstanceAs(findSemaphoreByName("s3"))
			assertThat(result.release.released).isEmpty()
			assertThat(result.release.deferred).containsExactly(k4)
			assertThat(result.release.signalsReset).isEqualTo(0)
			assertThat(result.trainId).isEqualTo(TRAIN)
		}
		assertThat(semaphoreAspects()).isEqualTo(aspects)
		assertThat(registry.getPathInfo(TRAIN)).isSameInstanceAs(pathInfo)
		assertThat(registry.getBlocks(TRAIN)).isEqualTo(held)
	}

	@Test
	fun approachLockedFirstBlockDefersTheWholeChain() =
		runBlocking {
			reserveThreeRoutes()
			enterR1()
			// s1 still shows proceed: the head may be booking k2 right now.
			assertThat(findSemaphoreByName("s1").signal.isAllowing(), "s1 after R2").isTrue()
			val outcomes = mutableListOf<RouteChainRelease>()

			Simulation
				.create {
					Process.activate(
						object : Process() {
							override suspend fun actions() {
								outcomes += releaseChain(r2.id)
								hold(0.5)
								outcomes += releaseChain(r2.id)
								hold(1.0)
								outcomes += releaseChain(r2.id)
							}
						}
					)
				}.run(10.0)

			val chain = r2.blocks + r3.blocks
			outcomes.take(2).forEach { result ->
				assertThat(result.state).isEqualTo(RouteChainState.LIVE)
				assertThat(result.release.released, "freed inside the booking window").isEmpty()
				assertThat(result.release.deferred, "the whole chain kept").isEqualTo(chain)
				assertThat(result.release.refused, "a deferral is not a refusal").isFalse()
			}
			assertThat(outcomes[0].release.signalsReset, "the first call set the chain's signals to STOP")
				.isEqualTo(2)
			assertThat(findSemaphoreByName("s1").signal).isEqualTo(Signal.STOP)
			assertThat(outcomes[2].release.released, "the retry past the window frees all").isEqualTo(chain)
			assertThat(outcomes[2].release.deferred).isEmpty()
			assertThat(registry.getBlocks(TRAIN)).containsExactly(*r1.blocks.toTypedArray())
		}

	@Test
	fun chainSignalsGoToStopNewestRouteFirst() {
		reserveThreeRoutes()
		enterR1()
		val log = mutableListOf<String>()
		listOf("s1", "s3").forEach { name ->
			findSemaphoreByName(name).addPropertyChangeListener(
				ContextPropertyChangeListener { event -> log += "$name: ${event.oldValue} -> ${event.newValue}" }
			)
		}
		assertThat(findSemaphoreByName("s3").signal.isAllowing(), "s3 after R3").isTrue()

		releaseChain(r2.id)

		assertThat(log.map { it.substringBefore(':') }, "R3's start signal first, then R2's")
			.containsExactly("s3", "s1")
		assertThat(log.all { it.endsWith("-> ${Signal.STOP}") }).isTrue()
	}

	@Test
	fun keptRoutesKeepTheirClearedSignals() {
		reserveThreeRoutes()
		assertThat(aIn().signal.isAllowing(), "the entry signal of R1").isTrue()
		assertThat(service.signalClearedFor(aIn())).isEqualTo(TRAIN)

		releaseChain(r2.id)

		assertThat(aIn().signal.isAllowing(), "R1 keeps its entry signal").isTrue()
		assertThat(service.signalClearedFor(aIn())).isEqualTo(TRAIN)
		assertThat(findSemaphoreByName("s1").signal).isEqualTo(Signal.STOP)
		assertThat(findSemaphoreByName("s3").signal).isEqualTo(Signal.STOP)
	}

	@Test
	fun wholeHoldingReleaseSetsEveryLedgerSignalOfTheTrainToStop() {
		val s1 = findSemaphoreByName("s1")
		val s3 = findSemaphoreByName("s3")
		val only = assertReservationSuccess(service.reservePath(TRAIN, s3, inOutNamed("B")))
		val id = checkNotNull(only.routeId)
		// A signal lit for train1 outside the route's own signal set (a write outside the reservation flow).
		s1.signal = Signal.FREE
		service.recordExternalClearedSemaphore(TRAIN, s1)
		// The route's start signal at STOP: nothing approach-locked, so the chain is freed.
		s3.signal = Signal.STOP

		val result = releaseChain(id)

		assertThat(result.state).isEqualTo(RouteChainState.LIVE)
		assertThat(result.release.deferred).isEmpty()
		assertThat(registry.getBlocks(TRAIN), "the whole holding is gone").isEmpty()
		assertThat(s1.signal, "the train's last lit signal").isEqualTo(Signal.STOP)
		assertThat(service.hasClearedSignals(TRAIN), "the ledger keeps nothing for a train holding nothing").isFalse()
		assertThat(result.release.signalsReset, "s1 is counted").isEqualTo(1)
	}

	@Test
	fun aReleaseThatKeepsARouteLeavesItsForeignEntryLit() {
		reserveThreeRoutes()
		enterR1()
		findSemaphoreByName("s1").signal = Signal.STOP
		// A's out-signal is lit for train1 outside the reservation flow; it is no end signal of a chain block.
		val aOut = inOutNamed("A").outSemaphore
		aOut.signal = Signal.FREE
		service.recordExternalClearedSemaphore(TRAIN, aOut)
		assertThat(aIn().signal.isAllowing(), "A's entry signal, lit for the kept R1").isTrue()

		val result = releaseChain(r2.id)

		assertThat(result.release.released, "the chain R2+R3 is freed").isEqualTo(r2.blocks + r3.blocks)
		assertThat(aIn().signal.isAllowing(), "the kept route's entry stays lit").isTrue()
		assertThat(aOut.signal.isAllowing(), "the foreign signal of a train that keeps a route stays lit").isTrue()
		assertThat(service.signalClearedFor(aOut)).isEqualTo(TRAIN)
	}

	@Test
	fun chainIdsDieWithTheRelease() {
		reserveThreeRoutes()
		enterR1()
		findSemaphoreByName("s1").signal = Signal.STOP
		releaseChain(r2.id)

		assertThat(registry.heldRoute(2L)).isNull()
		assertThat(registry.heldRoute(3L)).isNull()
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L)
		val again = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B")))
		assertThat(again.routeId, "the next commit gets a new id").isNotNull().isEqualTo(4L)
	}

	private fun assertNothingChanged(
		result: RouteChainRelease,
		aspects: Map<String, Signal>
	) {
		assertThat(result.release.released).isEmpty()
		assertThat(result.release.deferred).isEmpty()
		assertThat(result.release.signalsReset).isEqualTo(0)
		assertThat(result.release.refused).isFalse()
		assertThat(semaphoreAspects()).isEqualTo(aspects)
		assertThat(registry.getBlocks(TRAIN).toSet()).isEqualTo(allBlocks.toSet())
		assertThat(registry.heldRoutes().map { it.id }).containsExactly(1L, 2L, 3L)
	}

	private companion object {
		const val TRAIN = "train1"
	}
}
