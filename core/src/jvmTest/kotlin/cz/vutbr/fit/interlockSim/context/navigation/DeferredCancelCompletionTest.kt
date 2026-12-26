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
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEvent
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEventType
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyListener
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The time release of a deferred dispatcher cancel (Issue #1664; ruling of the traffic-simulation-expert and the
 * railway-civil-engineer, 2026-12-14: fork 1 (a) void, fork 2 (A) kernel table).
 *
 * Under approach locking (*přibližovací závěr*) the dispatcher cancels once, and the time release (*časové rušení
 * závěru*) finishes the release. A cancel the kernel deferred and the command executor registered
 * ([PathReservationService.rememberDeferredTrainCancel], [PathReservationService.rememberDeferredRouteCancel]) is
 * completed at the start of the next expiry call after its booking window has closed (strictly later than the
 * window's end) and once no train is in approach: the same detailed release runs again, so the 1 s window and the
 * approach-lock check are unchanged. It is the same command: it keeps the registered author (C7) and is no counted
 * automatic (R6) -- no `ReservationExpired`, no expiry act.
 *
 * The pending cancel is voided when the train is granted a route after the deferral or enters a deferred block; the
 * requester of a reservation call is exempt from that call's completion; a deferral nobody registered (the sweeper's,
 * C1's) is never completed here.
 *
 * Runs on the two-switch line (`A - k1 - s1 - k2 - swX - k3 - s3 - k4 - swY - k5 - s5 - k6 - B`): train1 waits at
 * `A` with the route `A -> s1` (R1, block k1) set and the entry signal at proceed, so k1 is approach-locked.
 */
class DeferredCancelCompletionTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	/** Counts each `BLOCK_RELEASED` per block. */
	private class ReleaseCounter : BlockOccupancyListener {
		val released = mutableListOf<DynamicTrackBlock>()

		override fun onBlockOccupancyChanged(event: BlockOccupancyEvent) {
			if (event.type == BlockOccupancyEventType.BLOCK_RELEASED) released += event.block
		}
	}

	private val defaultService: DefaultPathReservationService get() = service as DefaultPathReservationService

	private val counter = ReleaseCounter()

	/** Reserves `A -> s1` for [TRAIN] (route R1, block k1); its entry signal shows proceed. */
	private fun reserveR1(): DynamicTrackBlock {
		val head = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s1")))
		assertThat(inOutNamed("A").inSemaphore.signal.isAllowing(), "the entry signal").isTrue()
		registry.addBlockOccupancyListener(counter)
		return head.reservedBlocks.single()
	}

	/** The dispatcher's by-train cancel as the executor carries it out: deferred, then registered. */
	private fun cancelByTrain(author: ActionAuthor? = ActionAuthor.LLM): PathRelease {
		val release = service.releasePathDetailed(TRAIN)
		if (release.deferred.isNotEmpty() && !release.refused) service.rememberDeferredTrainCancel(TRAIN, author)
		return release
	}

	/** Runs [body] as one kDisco process, to [RUN_END]. */
	private fun simulate(body: suspend Process.() -> Unit) =
		runBlocking {
			Simulation
				.create {
					Process.activate(
						object : Process() {
							override suspend fun actions() = body()
						}
					)
				}.run(RUN_END)
		}

	private fun isPending(): Boolean = defaultService.deferredCancels.isPending(TRAIN)

	@Test
	fun `a registered by-train cancel completes with no re-issue once the window has ended`() {
		val head = reserveR1()
		val heldInWindow = mutableListOf<List<DynamicTrackBlock>>()
		val expiries = mutableListOf<Int>()

		simulate {
			assertThat(cancelByTrain().deferred, "the approach-locked head").containsExactly(head)
			hold(WINDOW_PROBE)
			expiries += service.expireStaleReservations()
			heldInWindow += registry.getBlocks(TRAIN)
			hold(PAST_WINDOW)
			expiries += service.expireStaleReservations()
		}

		assertThat(heldInWindow.single(), "a train still in approach keeps the head").containsExactly(head)
		assertThat(expiries, "counted expiries").containsExactly(0, 0)
		assertThat(head.getState()).isEqualTo(TrackFacility.State.FREE)
		assertThat(registry.getOwner(head)).isNull()
		assertThat(counter.released, "one BlockReleased").containsExactly(head)
		val done = service.completedDeferredCancels().single()
		assertThat(done.author, "the original author (C7)").isEqualTo(ActionAuthor.LLM)
		assertThat(done.trainId).isEqualTo(TRAIN)
		assertThat(done.routeId, "a by-train cancel").isNull()
		assertThat(done.deferredAt).isEqualTo(0.0)
		assertThat(done.completedAt).isEqualTo(WINDOW_PROBE + PAST_WINDOW)
		assertThat(done.released).containsExactly(head)
		assertThat(defaultService.expiry.wholeHoldingExpiryActs, "C1 acts").isEqualTo(0)
		assertThat(isPending()).isFalse()
	}

	@Test
	fun `a registered route cancel completes under the operator author`() {
		val head = reserveR1()
		val routeId = registry.heldRoutes().single().id

		simulate {
			val release = service.releaseRouteChain(routeId).release
			assertThat(release.deferred, "the deferred chain").containsExactly(head)
			service.rememberDeferredRouteCancel(routeId, ActionAuthor.OPERATOR)
			hold(PAST_WINDOW + WINDOW_PROBE)
			service.expireStaleReservations()
		}

		assertThat(registry.getBlocks(TRAIN)).isEmpty()
		assertThat(registry.heldRoutes()).isEmpty()
		assertThat(counter.released).containsExactly(head)
		val done = service.completedDeferredCancels().single()
		assertThat(done.author).isEqualTo(ActionAuthor.OPERATOR)
		assertThat(done.routeId).isEqualTo(routeId)
	}

	@Test
	fun `at the window's end itself the head stays held and the entry stays`() {
		val head = reserveR1()
		val heldAtEnd = mutableListOf<List<DynamicTrackBlock>>()
		val pendingAtEnd = mutableListOf<Boolean>()

		simulate {
			cancelByTrain()
			hold(WINDOW)
			service.expireStaleReservations()
			heldAtEnd += registry.getBlocks(TRAIN)
			pendingAtEnd += isPending()
			hold(WINDOW_PROBE)
			service.expireStaleReservations()
		}

		assertThat(heldAtEnd.single(), "held at the window's end (>=)").containsExactly(head)
		assertThat(pendingAtEnd.single(), "pending at the window's end").isTrue()
		assertThat(service.completedDeferredCancels().single().completedAt).isEqualTo(WINDOW + WINDOW_PROBE)
	}

	@Test
	fun `a re-issue inside the window keeps the first deferral time and releases once`() {
		val head = reserveR1()

		simulate {
			cancelByTrain(ActionAuthor.LLM)
			hold(WINDOW_PROBE)
			assertThat(cancelByTrain(ActionAuthor.LLM).deferred, "kept inside the window").containsExactly(head)
			// Past the first deferral's window, not past a window counted from the re-issue.
			hold(WINDOW_PROBE + SMALL_STEP)
			service.expireStaleReservations()
		}

		assertThat(counter.released, "one BlockReleased").containsExactly(head)
		val done = service.completedDeferredCancels().single()
		assertThat(done.deferredAt, "the first deferral time").isEqualTo(0.0)
		assertThat(registry.getBlocks(TRAIN)).isEmpty()
	}

	@Test
	fun `a re-issue after the window frees the head once and leaves nothing to complete`() {
		val head = reserveR1()

		simulate {
			cancelByTrain()
			hold(PAST_WINDOW + WINDOW_PROBE)
			assertThat(cancelByTrain().released, "freed by the re-issue").containsExactly(head)
			service.expireStaleReservations()
		}

		assertThat(counter.released, "one BlockReleased").containsExactly(head)
		assertThat(service.completedDeferredCancels(), "nothing left to complete").isEmpty()
		assertThat(isPending()).isFalse()
	}

	@Test
	fun `a route granted to the train after the deferral voids the pending cancel`() {
		val head = reserveR1()

		simulate {
			cancelByTrain()
			assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s3")))
			hold(PAST_WINDOW + WINDOW_PROBE)
			service.expireStaleReservations()
		}

		assertThat(registry.getOwner(head), "the head stays with the new route").isEqualTo(TRAIN)
		assertThat(registry.heldRoutes().size, "both routes stay").isEqualTo(2)
		assertThat(counter.released, "nothing freed").isEmpty()
		assertThat(service.completedDeferredCancels()).isEmpty()
		assertThat(isPending(), "voided").isFalse()
	}

	@Test
	fun `a cancel re-issued after a later grant replaces the superseded entry and completes once`() {
		// Cancel R1 by id (deferred), the dispatcher grants R2 (A -> s3, re-arming the entry signal), then cancels R1
		// again: the chain R1 + R2 defers. The grant superseded the first entry, so the re-issue replaces it and the
		// kernel completes it -- no counted C1 expiry, nothing left behind STOP signals.
		reserveR1()
		val r1 = registry.heldRoutes().single().id
		val remembered = mutableListOf<Boolean>()
		val chains = mutableListOf<List<Long>>()
		val expired = mutableListOf<Int>()

		simulate {
			service.releaseRouteChain(r1)
			remembered += service.rememberDeferredRouteCancel(r1, ActionAuthor.LLM)
			assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s3")))
			val chain = service.releaseRouteChain(r1)
			chains += chain.chainIds
			if (chain.release.deferred.isNotEmpty()) remembered += service.rememberDeferredRouteCancel(r1, ActionAuthor.LLM)
			hold(PAST_WINDOW + WINDOW_PROBE)
			expired += service.expireStaleReservations()
		}

		assertThat(chains.single().size, "the re-issued cancel takes the chain R1 + R2").isEqualTo(2)
		assertThat(remembered, "the re-issue replaces the superseded entry").containsExactly(true, true)
		assertThat(expired, "counted expiries").containsExactly(0)
		assertThat(registry.getBlocks(TRAIN), "the whole chain is freed").isEmpty()
		val done = service.completedDeferredCancels().single()
		assertThat(done.routeId).isEqualTo(r1)
		assertThat(defaultService.expiry.wholeHoldingExpiryActs, "C1 acts").isEqualTo(0)
		assertThat(isPending()).isFalse()
	}

	@Test
	fun `a route granted after the deferral and released again still voids the pending cancel`() {
		// The grant is recorded when it happens: freeing R2 again before the next expiry call does not revive the
		// superseded cancel of R1.
		val head = reserveR1()
		val r1 = registry.heldRoutes().single().id
		val r2Live = mutableListOf<Boolean>()

		simulate {
			service.releaseRouteChain(r1)
			service.rememberDeferredRouteCancel(r1, ActionAuthor.LLM)
			assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s3")))
			val r2 = registry.heldRoutes().last().id
			service.releaseRouteChain(r2)
			hold(PAST_WINDOW + WINDOW_PROBE)
			service.releaseRouteChain(r2)
			r2Live += registry.heldRoute(r2) != null
			service.expireStaleReservations()
		}

		assertThat(r2Live.single(), "R2 freed again").isFalse()
		assertThat(registry.getOwner(head), "the head stays").isEqualTo(TRAIN)
		assertThat(service.completedDeferredCancels(), "the superseded cancel never runs").isEmpty()
		assertThat(isPending(), "voided").isFalse()
	}

	@Test
	fun `a by-train cancel of a train standing on its head frees the approach-locked block and keeps the head`() {
		// train1 stands on k1 and holds s1 -> s3 with s1 at proceed, so the block behind s1 is approach-locked. The
		// cancel by train keeps the occupied head and the approach-locked block; the kernel waits only for the
		// unentered one and frees it after the window -- no re-issue, no counted expiry. The head stays held.
		val head = reserveR1()
		assertReservationSuccess(service.reservePath(TRAIN, findSemaphoreByName("s1"), findSemaphoreByName("s3")))
		val ahead = registry.getBlocks(TRAIN) - head
		val deferred = mutableListOf<List<DynamicTrackBlock>>()
		val expired = mutableListOf<Int>()

		simulate {
			head.enter(FakeTrackOccupant(TRAIN))
			deferred += cancelByTrain().deferred
			hold(PAST_WINDOW + WINDOW_PROBE)
			expired += service.expireStaleReservations()
		}

		assertThat(deferred.single().any { it in ahead }, "an approach-locked block ahead is kept").isTrue()
		assertThat(expired, "counted expiries").containsExactly(0)
		assertThat(registry.getBlocks(TRAIN), "only the occupied head stays held").containsExactly(head)
		assertThat(ahead.none { registry.getOwner(it) != null }, "every block ahead is freed").isTrue()
		assertThat(service.completedDeferredCancels().single().routeId, "a by-train cancel").isNull()
		assertThat(defaultService.expiry.wholeHoldingExpiryActs, "C1 acts").isEqualTo(0)
		assertThat(isPending()).isFalse()
	}

	@Test
	fun `a by-train cancel of a standing train with no approach lock registers nothing`() {
		val head = reserveR1()
		val registered = mutableListOf<Boolean>()
		val deferred = mutableListOf<List<DynamicTrackBlock>>()

		simulate {
			head.enter(FakeTrackOccupant(TRAIN))
			val release = service.releasePathDetailed(TRAIN)
			deferred += release.deferred
			registered += service.rememberDeferredTrainCancel(TRAIN, ActionAuthor.LLM)
		}

		assertThat(deferred.single(), "only the occupied head is kept").containsExactly(head)
		assertThat(registered.single(), "nothing to wait for").isFalse()
		assertThat(isPending()).isFalse()
	}

	@Test
	fun `a train entering the deferred head voids the pending cancel`() {
		val head = reserveR1()

		simulate {
			cancelByTrain()
			head.enter(FakeTrackOccupant(TRAIN))
			hold(PAST_WINDOW + WINDOW_PROBE)
			service.expireStaleReservations()
		}

		assertThat(registry.getOwner(head), "the entered head stays").isEqualTo(TRAIN)
		assertThat(counter.released).isEmpty()
		assertThat(service.completedDeferredCancels()).isEmpty()
		assertThat(isPending(), "voided").isFalse()
	}

	@Test
	fun `the requesting train is exempt from the completion of its own request's expiry call`() {
		val head = reserveR1()
		val heldAfterOwnRequest = mutableListOf<List<DynamicTrackBlock>>()

		simulate {
			cancelByTrain()
			hold(PAST_WINDOW + WINDOW_PROBE)
			defaultService.expireStaleReservations(TRAIN)
			heldAfterOwnRequest += registry.getBlocks(TRAIN)
			service.expireStaleReservations()
		}

		assertThat(heldAfterOwnRequest.single(), "held through the requester's own call").containsExactly(head)
		assertThat(service.completedDeferredCancels().single().trainId).isEqualTo(TRAIN)
	}

	@Test
	fun `the completion acts before C1 when the TTL falls on the same call`() {
		val head = reserveR1()
		val expired = mutableListOf<Int>()

		simulate {
			hold(BEFORE_TTL)
			cancelByTrain()
			hold(AFTER_TTL - BEFORE_TTL)
			expired += service.expireStaleReservations()
		}

		assertThat(expired.single(), "counted expiries").isEqualTo(0)
		assertThat(defaultService.expiry.wholeHoldingExpiryActs, "C1 acts").isEqualTo(0)
		assertThat(defaultService.expiry.expiredHoldingCount, "C1 completions").isEqualTo(0)
		assertThat(service.completedDeferredCancels().single().released).containsExactly(head)
	}

	@Test
	fun `a deferral nobody registered is not completed here`() {
		val head = reserveR1()

		simulate {
			assertThat(service.releasePathDetailed(TRAIN).deferred).containsExactly(head)
			hold(PAST_WINDOW + WINDOW_PROBE)
			service.expireStaleReservations()
		}

		assertThat(registry.getBlocks(TRAIN), "still held: only a re-issue or C1 frees it").containsExactly(head)
		assertThat(service.completedDeferredCancels()).isEmpty()
	}

	@Test
	fun `a C1 deferral completes by its own retry and records no deferred cancel`() {
		val head = reserveR1()
		val expired = mutableListOf<Int>()

		simulate {
			hold(AFTER_TTL)
			expired += service.expireStaleReservations()
			hold(PAST_WINDOW + WINDOW_PROBE)
			expired += service.expireStaleReservations()
		}

		assertThat(expired, "C1 deferred, then completed").containsExactly(0, 1)
		assertThat(head.getState()).isEqualTo(TrackFacility.State.FREE)
		assertThat(service.completedDeferredCancels()).isEmpty()
	}

	@Test
	fun `unregistering the train clears its pending cancel`() {
		reserveR1()

		simulate {
			cancelByTrain()
			service.unregister(TRAIN)
		}

		assertThat(isPending()).isFalse()
		assertThat(service.completedDeferredCancels()).isEmpty()
	}

	@Test
	fun `a registration with nothing held is refused`() {
		assertThat(service.rememberDeferredTrainCancel(TRAIN, ActionAuthor.LLM)).isFalse()
		assertThat(service.rememberDeferredRouteCancel(UNKNOWN_ROUTE, ActionAuthor.LLM)).isFalse()
		assertThat(isPending()).isFalse()
	}

	private companion object {
		const val TRAIN = "train1"
		const val RUN_END = 200.0

		/** The booking window armed by a deferral (`RouteReleaser.APPROACH_LOCK_DEFER_SECONDS`). */
		const val WINDOW = 1.0

		/** Inside the window. */
		const val WINDOW_PROBE = 0.5

		/** Added to [WINDOW_PROBE]: strictly past the window. */
		const val PAST_WINDOW = 1.0

		const val SMALL_STEP = 0.2

		/** The kernel TTL is 60 simulated seconds from the registration (t = 0). */
		const val BEFORE_TTL = 59.5
		const val AFTER_TTL = 61.0
		const val UNKNOWN_ROUTE = 99L
	}
}
