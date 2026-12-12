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

import assertk.all
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEvent
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEventType
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyListener
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.ThrowingBlockReleaseListener
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The deferred head of an approach-locked release and the failed drop next to it (Issue #1623, SP10.3; ruling of the
 * traffic-simulation-expert, 2026-12-12: shape (c), option A).
 *
 * The `1B-SP12.8` "known gap" assumed that a drop which fails inside `RouteReleaser.releaseAllBut` can leave a block
 * FREE but still registered, so the kernel stops judging the train and only the orphan sweeper frees its deferred head.
 * No path builds that state: `cancelPathSetup` makes the block FREE before anything in it can throw, and
 * `PathReservationRegistry.unregisterBlock` drops the ownership first (a guard and three map removals, which cannot
 * throw); every step that can throw runs after that drop. These tests drive each failure that can be contained there
 * and pin "FREE and unowned, never FREE and registered":
 *
 * - a release listener that throws on every `BLOCK_RELEASED` (the cancel's own event and the drop's announcement);
 * - a throwing `RouteStore.onBlockReleased`. Its seam is the registry's `simTimeSource`: the route store samples
 *   it when a route's last block leaves (the renewal figures of #1589), so a time source that throws there makes
 *   the step after the ownership drop throw. The funnel `RouteReleaser.dropFreedBlock` must still clear the block's
 *   approach-lock deferral entry and announce the release, after the registry cleanup.
 *
 * The deferred head itself stays RESERVED and registered while a train may be in approach. After the window a
 * re-issued cancel (the dispatcher's command, C7) frees it; without one, the C1 expiry frees it at the TTL and is
 * counted, as before. The kernel does not free it by itself here (that is #1664).
 */
class DeferredHeadDropFailureTest : PathReservationServiceTestBase() {
	/** A time source that throws while [armed]: the seam that makes `RouteStore.onBlockReleased` throw. */
	private class ArmableClock {
		var armed = false

		fun now(): Double {
			check(!armed) { CLOCK_FAILURE }
			return 0.0
		}
	}

	/** Records each `BLOCK_RELEASED` with the registry owner of the block at the moment of the event. */
	private class OwnerAtReleaseListener(
		private val registry: PathReservationRegistry
	) : BlockOccupancyListener {
		val released = mutableListOf<Pair<DynamicTrackBlock, String?>>()

		override fun onBlockOccupancyChanged(event: BlockOccupancyEvent) {
			if (event.type != BlockOccupancyEventType.BLOCK_RELEASED) return
			released += event.block to registry.getOwner(event.block)
		}
	}

	/** A train waiting at the entry of `inOut1 -> inOut2`: the entry shows proceed, the first block is approach-locked. */
	private fun reserveInApproach(
		on: PathReservationService = service,
		trainId: String = TRAIN
	): List<DynamicTrackBlock> {
		val blocks = assertReservationSuccess(on.reservePath(trainId, inOut1, inOut2)).reservedBlocks
		(blocks.first().reservedFrom as DynamicInOut).inSemaphore.signal = Signal.FREE
		return blocks
	}

	private fun assertNoFreeRegisteredBlock(
		registry: PathReservationRegistry,
		trainId: String
	) {
		registry.getBlocks(trainId).forEach { block ->
			assertThat(block.getState(), "state of the still registered $block").isEqualTo(TrackFacility.State.RESERVED)
		}
	}

	@Test
	fun `a throwing release listener leaves every freed block FREE and unowned and the head reserved`() {
		val blocks = reserveInApproach()
		val throwing = ThrowingBlockReleaseListener()
		environment.addBlockOccupancyListener(throwing)
		registry.addBlockOccupancyListener(throwing)

		val release = service.releasePathDetailed(TRAIN)

		assertThat(release.deferred, "the approach-locked head").containsExactly(blocks.first())
		assertThat(release.released, "the freed tail, announced or not").isEqualTo(blocks.drop(1))
		blocks.drop(1).forEach { block ->
			assertThat(block.getState(), "state of the freed $block").isEqualTo(TrackFacility.State.FREE)
			assertThat(registry.getOwner(block), "owner of the freed $block").isNull()
		}
		assertThat(registry.getBlocks(TRAIN), "what the train still holds").containsExactly(blocks.first())
		assertNoFreeRegisteredBlock(registry, TRAIN)
	}

	@Test
	fun `a throwing step after the ownership drop still clears the deferral and announces the release after it`() {
		val clock = ArmableClock()
		val ownRegistry = PathReservationRegistry(simulationContext, clock::now)
		val ownService =
			DefaultPathReservationService(navigator, simulationContext, ownRegistry, pathInfoBuilder, routeFinder)
		val blocks = reserveInApproach(ownService)
		val head = blocks.first()
		val entry = (head.reservedFrom as DynamicInOut).inSemaphore
		// The partial release frees the tail and defers the head: its deferral window is armed until t = 1.0.
		assertThat(ownService.releasePathDetailed(TRAIN).deferred, "the deferred head").containsExactly(head)
		// The head alone is left in its route, so dropping it removes the route's last block -- the step that samples
		// the time source. Its cancel runs first, as in releaseAllBut.
		head.cancelPathSetup(head.reservedFrom!!)
		val listener = OwnerAtReleaseListener(ownRegistry)
		ownRegistry.addBlockOccupancyListener(listener)

		clock.armed = true
		val drop = runCatching { ownService.dropFreedBlock(TRAIN, head) }
		clock.armed = false

		// The failure is still reported to the caller (releaseAllBut logs it at WARN) ...
		assertFailure { drop.getOrThrow() }.all {
			isInstanceOf<IllegalStateException>()
			hasMessage(CLOCK_FAILURE)
		}
		// ... but the block is FREE and unowned, never FREE and registered ...
		assertThat(head.getState()).isEqualTo(TrackFacility.State.FREE)
		assertThat(ownRegistry.getOwner(head), "owner of the dropped head").isNull()
		assertThat(ownRegistry.getBlocks(TRAIN), "what the train still holds").isEmpty()
		// ... and the release is announced once, after the registry cleanup (SP7 demand 3).
		assertThat(listener.released, "BLOCK_RELEASED (block, owner at the event)").containsExactly(head to null)

		// The deferral entry went with the block: a new route over the same head, its entry at STOP, is not kept back
		// by a booking window that belonged to the old route (the window would still be open at t = 0).
		val again = reserveInApproach(ownService, OTHER)
		entry.signal = Signal.STOP
		val second = ownService.releasePathDetailed(OTHER)
		assertThat(second.deferred, "kept by a stale booking window").isEmpty()
		assertThat(second.released, "freed").isEqualTo(again)
	}

	@Test
	fun `a train in approach keeps the head through the window and a re-issued cancel then frees it`() =
		runBlocking {
			val blocks = reserveInApproach()
			val head = blocks.first()
			val listener = OwnerAtReleaseListener(registry)
			val outcomes = mutableListOf<PathRelease>()
			val heldAfterWindow = mutableListOf<List<DynamicTrackBlock>>()

			Simulation
				.create {
					Process.activate(
						object : Process() {
							override suspend fun actions() {
								outcomes += service.releasePathDetailed(TRAIN)
								hold(WINDOW_PROBE)
								outcomes += service.releasePathDetailed(TRAIN)
								// Past the window nothing in the kernel frees the head on its own (#1664 would).
								hold(PAST_WINDOW)
								heldAfterWindow += registry.getBlocks(TRAIN)
								registry.addBlockOccupancyListener(listener)
								// The dispatcher's re-issued cancel: the same command, so it keeps its author (C7).
								outcomes += service.releasePathDetailed(TRAIN)
							}
						}
					)
				}.run(RUN_END)

			assertThat(outcomes[0].deferred, "kept in approach").containsExactly(head)
			assertThat(outcomes[1].deferred, "kept inside the window").containsExactly(head)
			assertThat(outcomes[1].released, "freed inside the window").isEmpty()
			assertThat(heldAfterWindow.single(), "held after the window, before the re-issue").containsExactly(head)
			assertThat(outcomes[2].deferred, "kept after the re-issue").isEmpty()
			assertThat(outcomes[2].released, "freed by the re-issue").containsExactly(head)
			assertThat(listener.released, "BLOCK_RELEASED of the re-issue").containsExactly(head to null)
			assertThat(registry.getBlocks(TRAIN)).isEmpty()
		}

	@Test
	fun `with no re-issue the deferred head is freed by the counted C1 expiry at the TTL, as before`() =
		runBlocking {
			val blocks = reserveInApproach()
			val head = blocks.first()
			val expiredAtTtl = mutableListOf<Int>()
			val heldBeforeTtl = mutableListOf<List<DynamicTrackBlock>>()

			Simulation
				.create {
					Process.activate(
						object : Process() {
							override suspend fun actions() {
								service.releasePathDetailed(TRAIN)
								hold(BEFORE_TTL)
								assertThat(service.expireStaleReservations(), "expiries before the TTL").isEqualTo(0)
								heldBeforeTtl += registry.getBlocks(TRAIN)
								hold(AFTER_TTL - BEFORE_TTL)
								expiredAtTtl += service.expireStaleReservations()
							}
						}
					)
				}.run(RUN_END_TTL)

			assertThat(heldBeforeTtl.single(), "held before the TTL").containsExactly(head)
			assertThat(expiredAtTtl.single(), "completed (counted) expiries at the TTL").isEqualTo(1)
			assertThat(head.getState()).isEqualTo(TrackFacility.State.FREE)
			assertThat(registry.getBlocks(TRAIN)).isEmpty()
		}

	private companion object {
		const val TRAIN = "train1"
		const val OTHER = "train2"
		const val CLOCK_FAILURE = "route store failure (test)"

		/** Inside the 1.0 s booking window armed by the first release. */
		const val WINDOW_PROBE = 0.5

		/** Added to [WINDOW_PROBE]: strictly past the window. */
		const val PAST_WINDOW = 1.0
		const val RUN_END = 10.0

		/** The kernel TTL is 60 simulated seconds from the newest registration (t = 0). */
		const val BEFORE_TTL = 30.0
		const val AFTER_TTL = 61.0
		const val RUN_END_TTL = 100.0
	}
}
