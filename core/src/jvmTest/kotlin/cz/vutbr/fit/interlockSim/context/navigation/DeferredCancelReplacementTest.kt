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
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The reroute exemption of a pending deferred cancel (Issue #1664 x #1677; ruling of the traffic-simulation-expert,
 * 2026-12-15): a reroute is one act of the dispatcher (*rušení jízdní cesty* + setting the new route), so the
 * replacement does not void the time release (*časové rušení závěru*) of the route it replaces.
 *
 * A later route of the train is exempt from voiding only if ALL hold: the entry is a cancel by route id, the route
 * was granted as the replacement of exactly that id ([DeferredCancelTable.onGrant]), it shares no block with
 * the cancelled chain, and it is not in the cancelled route's chain at completion. Every other later route voids.
 *
 * The exempt case is not reachable end to end today (the strict FREE rule refuses a replacement that shares the
 * approach-locked first section, see `RerouteAfterDeferredCancelTest`), so the table's decision is pinned here with
 * routes opened directly in the registry and recording releases. Two-switch line
 * (`A - k1 - s1 - k2 - swX - k3 - s3 - k4 - swY - k5 - s5 - k6 - B`): R1 = `A -> s1` (k1); a far route uses k6.
 */
class DeferredCancelReplacementTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	private val defaultService: DefaultPathReservationService get() = service as DefaultPathReservationService

	private val chainCalls = mutableListOf<Long>()
	private val trainCalls = mutableListOf<String>()
	private var chainIds: (Long) -> List<Long> = { listOf(it) }
	private var chainState = RouteChainState.LIVE
	private var bookingWindowOpen = false

	/** A table over the real registry whose releases are recorded and always go through. */
	private fun table() =
		DeferredCancelTable(
			registry,
			{ trainId ->
				trainCalls += trainId
				PathRelease(registry.getBlocks(trainId), emptyList())
			},
			{ id ->
				chainCalls += id
				RouteChainRelease(chainState, listOf(id), PathRelease(registry.heldRoute(id)?.blocks.orEmpty(), emptyList()))
			},
			{ id -> chainIds(id) },
			{ bookingWindowOpen }
		)

	private val k1: DynamicTrackBlock get() = blockBetween("A", "s1")
	private val k6: DynamicTrackBlock get() = blockBetween("s5", "B")

	/** Reserves `A -> s1` for [TRAIN]: route R1, block k1. */
	private fun reserveR1(): Long {
		assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), findSemaphoreByName("s1")))
		return registry.heldRoutes().single().id
	}

	/** Opens a route of [TRAIN] over [block] directly in the registry, as a granted route would. */
	private fun openRoute(block: DynamicTrackBlock): Long {
		registry.registerAtomic(TRAIN, listOf(block))
		return registry.openRoute(TRAIN, findSemaphoreByName("s5"), inOutNamed("B"), listOf(block))
	}

	/** A block of the line other than [except], for a second route. */
	private fun otherBlock(vararg except: DynamicTrackBlock): DynamicTrackBlock =
		simulationContext
			.getGraph()
			.values()
			.filterIsInstance<DynamicTrackBlock>()
			.first { it !in except }

	@Test
	fun `the noted disjoint replacement of the cancelled route keeps the cancel and the completion goes ahead`() {
		val r1 = reserveR1()
		val table = table()
		assertThat(table.rememberRouteCancel(r1, ActionAuthor.LLM)).isTrue()
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1)

		table.complete(null)

		assertThat(chainCalls, "the chain release of R1").containsExactly(r1)
		val done = table.completed().single()
		assertThat(done.routeId).isEqualTo(r1)
		assertThat(done.author, "the reroute's author").isEqualTo(ActionAuthor.LLM)
		assertThat(table.isPending(TRAIN)).isFalse()
		assertThat(registry.heldRoute(r2)?.blocks.orEmpty(), "the replacement stays").containsExactly(k6)
	}

	@Test
	fun `a later route without a note voids the pending cancel`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		table.onGrant(TRAIN, openRoute(k6), null)

		table.complete(null)

		assertVoided(table)
	}

	@Test
	fun `a note for another route id voids the pending cancel`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1 + OTHER_ROUTE_OFFSET)
		assertThat(table.replacementsOf(TRAIN), "nothing noted").isEmpty()

		table.complete(null)

		assertVoided(table)
	}

	@Test
	fun `a by-train cancel is never exempt, even with a noted replacement`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberTrainCancel(TRAIN, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1)

		table.complete(null)

		assertThat(trainCalls, "no by-train release").isEmpty()
		assertVoided(table)
	}

	@Test
	fun `a noted replacement over a block of the cancelled chain voids the pending cancel`() {
		val r1 = reserveR1()
		assertReservationSuccess(service.reservePath(TRAIN, findSemaphoreByName("s1"), findSemaphoreByName("s3")))
		val r1b = registry.heldRoutes().last().id
		val table = table()
		chainIds = { listOf(r1, r1b) }
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		// The chain's last block leaves R1b and comes back as the replacement, so it lies in the entry's blocks.
		val shared = registry.heldRoute(r1b)!!.blocks.last()
		val noted = mutableListOf<Set<Long>>()

		simulate {
			shared.cancelPathSetup(findSemaphoreByName("s1"))
			assertThat(registry.unregisterBlock(TRAIN, shared), "the block leaves R1b").isTrue()
			registry.registerAtomic(TRAIN, listOf(shared))
			val r2 = registry.openRoute(TRAIN, findSemaphoreByName("s1"), findSemaphoreByName("s3"), listOf(shared))
			table.onGrant(TRAIN, r2, r1)
			noted += table.replacementsOf(TRAIN)
			table.complete(null)
		}

		assertThat(noted.single(), "noted").isNotEmpty()
		assertVoided(table)
	}

	@Test
	fun `a noted replacement inside the cancelled route's chain voids the pending cancel`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1)
		chainIds = { listOf(r1, r2) }

		table.complete(null)

		assertVoided(table)
	}

	@Test
	fun `entering a deferred block voids the pending cancel also with an exempt replacement`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1)
		k1.enter(FakeTrackOccupant(TRAIN))

		table.complete(null)

		assertVoided(table)
	}

	@Test
	fun `a second un-noted later route beside the exempt one voids the pending cancel`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1)
		table.onGrant(TRAIN, openRoute(otherBlock(k1, k6)), null)

		table.complete(null)

		assertVoided(table)
	}

	@Test
	fun `a cancelled route no longer live voids the pending cancel also with an exempt replacement`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1)
		chainState = RouteChainState.ENTERED

		table.complete(null)

		assertThat(table.completed()).isEmpty()
		assertThat(table.isPending(TRAIN), "voided").isFalse()
	}

	@Test
	fun `a grant released again before the completion still voids the pending cancel`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, null)
		assertThat(registry.unregisterBlock(TRAIN, k6), "R2 freed again").isTrue()

		table.complete(null)

		assertVoided(table)
	}

	@Test
	fun `a withdrawn grant takes nothing from the pending cancel`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, null)
		registry.withdrawRoute(r2)
		table.onWithdraw(TRAIN, r2)

		table.complete(null)

		assertThat(chainCalls, "the chain release of R1").containsExactly(r1)
		assertThat(table.completed().single().routeId).isEqualTo(r1)
	}

	@Test
	fun `a re-issued cancel replaces an entry a grant superseded`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		assertThat(table.rememberRouteCancel(r1, ActionAuthor.LLM), "not superseded: the first entry stays").isFalse()
		table.onGrant(TRAIN, openRoute(k6), null)

		assertThat(table.rememberRouteCancel(r1, ActionAuthor.OPERATOR), "superseded: replaced").isTrue()
		table.complete(null)

		assertThat(chainCalls, "the chain release of R1").containsExactly(r1)
		assertThat(table.completed().single().author, "the re-issue's author").isEqualTo(ActionAuthor.OPERATOR)
	}

	@Test
	fun `a route cancel waits only for the blocks of the cancelled route's chain`() {
		// R2 is a later route of the train outside R1's chain: it is not part of the cancel of R1. Once another
		// release freed R1's block, nothing of the cancel is left and the entry is dropped without a release.
		val r1 = reserveR1()
		openRoute(k6)
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		val freed = mutableListOf<Boolean>()

		simulate {
			k1.cancelPathSetup(inOutNamed("A"))
			freed += registry.unregisterBlock(TRAIN, k1)
			table.complete(null)
		}

		assertThat(freed.single(), "R1's block freed by another release").isTrue()

		assertThat(chainCalls, "no chain release").isEmpty()
		assertThat(table.completed(), "no completion").isEmpty()
		assertThat(table.isPending(TRAIN), "dropped").isFalse()
	}

	@Test
	fun `no release is tried while a block of the entry is inside its booking window`() {
		val r1 = reserveR1()
		val table = table()
		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		bookingWindowOpen = true

		table.complete(null)

		assertThat(chainCalls, "no release inside the window").isEmpty()
		assertThat(table.isPending(TRAIN), "the entry stays").isTrue()
		bookingWindowOpen = false
		table.complete(null)
		assertThat(chainCalls, "the release once the window has ended").containsExactly(r1)
	}

	@Test
	fun `a note with no pending entry or for another train changes nothing`() {
		val r1 = reserveR1()
		val table = table()
		val r2 = openRoute(k6)
		table.onGrant(TRAIN, r2, r1)
		assertThat(table.isPending(TRAIN)).isFalse()
		assertThat(table.replacementsOf(TRAIN)).isEmpty()

		table.rememberRouteCancel(r1, ActionAuthor.LLM)
		table.onGrant(OTHER_TRAIN, r2, r1)

		assertThat(table.replacementsOf(TRAIN), "another train's note").isEmpty()
	}

	@Test
	fun `with the real release the completion beside an exempt replacement is refused and the entry stays`() {
		// The ruling's completion check: after an exempt completion the train would keep the replacement, but the
		// replacement is not on the PathInfo the chain-release preflight trims, so the preflight refuses. The entry
		// stays pending (no void, no completion) and C1 at the TTL stays the backstop -- no worse than before.
		val r1 = reserveR1()
		val expired = mutableListOf<Int>()

		simulate {
			assertThat(service.releaseRouteChain(r1).release.deferred, "the deferred chain").containsExactly(k1)
			service.rememberDeferredRouteCancel(r1, ActionAuthor.LLM)
			val r2 = openRoute(k6)
			defaultService.deferredCancels.onGrant(TRAIN, r2, r1)
			hold(PAST_WINDOW)
			expired += service.expireStaleReservations()
		}

		assertThat(expired.single(), "counted expiries").isEqualTo(0)
		assertThat(registry.getBlocks(TRAIN).toSet(), "nothing freed").isEqualTo(setOf(k1, k6))
		assertThat(service.completedDeferredCancels()).isEmpty()
		assertThat(defaultService.deferredCancels.isPending(TRAIN), "the entry stays").isTrue()
	}

	@Test
	fun `a granted planned replacement of the cancelled route is noted, and voids when it extends the chain`() {
		// The plumbing through the kernel: a planned grant with replacesRouteId notes the replacement. On this line
		// the only grantable one continues R1 (s1 -> s3), so it lies in R1's chain and the cancel is voided.
		val r1 = reserveR1()
		val noted = mutableListOf<Set<Long>>()

		simulate {
			service.releaseRouteChain(r1)
			service.rememberDeferredRouteCancel(r1, ActionAuthor.LLM)
			val result =
				service.reservePlannedPath(
					TRAIN,
					findSemaphoreByName("s1"),
					findSemaphoreByName("s3"),
					plannedS1ToS3(replacesRouteId = r1)
				)
			assertThat(result).isInstanceOf(PathReservationService.ReservationResult.Success::class)
			noted += defaultService.deferredCancels.replacementsOf(TRAIN)
			hold(PAST_WINDOW)
			service.expireStaleReservations()
		}

		val r2 = registry.heldRoutes().last().id
		assertThat(noted.single(), "the noted replacement").isEqualTo(setOf(r2))
		assertThat(registry.getOwner(k1), "nothing freed").isEqualTo(TRAIN)
		assertThat(service.completedDeferredCancels()).isEmpty()
		assertThat(defaultService.deferredCancels.isPending(TRAIN), "voided").isFalse()
	}

	private fun plannedS1ToS3(replacesRouteId: Long?): PlannedRoute {
		val path = navigator.findAllSwitchConstrainedPaths(findSemaphoreByName("s1"), findSemaphoreByName("s3"), MAX_DEPTH)
		val blocks = path.first().map { it.getTrackBlock() as DynamicTrackBlock }.distinct()
		return PlannedRoute(
			snapshotTick = 1L,
			drainTick = 1L,
			routeKey = "s1-s3",
			fromName = "s1",
			sections = blocks.map { PlannedSection(BlockIdentity.stableBlockId(it), it) },
			switches = emptyList(),
			sectionsMustBeFree = replacesRouteId != null,
			replacesRouteId = replacesRouteId
		)
	}

	private fun assertVoided(table: DeferredCancelTable) {
		assertThat(chainCalls, "no chain release").isEmpty()
		assertThat(table.completed(), "no completion").isEmpty()
		assertThat(table.isPending(TRAIN), "voided").isFalse()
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

	private companion object {
		const val TRAIN = "train1"
		const val OTHER_TRAIN = "train2"
		const val OTHER_ROUTE_OFFSET = 7L
		const val RUN_END = 200.0

		/** Strictly past the 1 s booking window of a deferral at t = 0. */
		const val PAST_WINDOW = 1.5
		const val MAX_DEPTH = 20
	}
}
