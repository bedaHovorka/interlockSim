/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryTotalsQuery
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.LiftedStackFixture
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.ThrowingBlockReleaseListener
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * A single failed drop next to a deferred head, in a run with the orphan sweeper wired (Issue #1623, SP10.3; ruling of
 * the traffic-simulation-expert, 2026-12-12: option A).
 *
 * A route `A -> B` is planted for a queued owner, whose entry signal shows proceed, so the route's first block is
 * approach-locked. At one control step the dispatcher cancels it (`releaseRouteDetailed`, the `cancel_route` release)
 * while a release listener throws: every drop of that cancel fails after its ownership drop, the head is deferred. Two
 * control steps later, past the booking window, the dispatcher re-issues the cancel -- the same command, so it keeps
 * its author (C7) -- and it frees the head. The sweeper runs in every control step, with a threshold below the kernel
 * TTL, so it would act first if anything were left for it.
 *
 * Pinned: no block of the failed drops is ever left FREE and registered, the sweeper never acts on the owner
 * (`ORPHAN_SWEEP` count 0 for that holding), and no kernel expiry acts either: the run stays clean.
 */
class DeferredHeadDropFailureSweeperTest : DispatcherKoinTestBase() {
	private class Run(
		val failedCancel: RouteRelease,
		val reissue: RouteRelease,
		val sweeperReleases: List<String>,
		val sweeperTailReleases: List<String>,
		val freeRegistered: List<String>,
		val sweeper: OrphanReservationSweeper,
		val planted: List<DynamicTrackBlock>,
		val registry: PathReservationRegistry,
		val expired: Int,
		val totals: ExpiryTotalsQuery
	)

	private fun plantedContext(): Pair<DefaultSimulationContext, List<DynamicTrackBlock>> {
		val context = LiftedStackFixture().loadShuntingLoopContext().tracked()
		val inOuts = context.getInOuts()
		val planted =
			context.getRoutingServices().getPathReservationService().reservePath(
				OWNER,
				context.toDynamic(inOuts.single { it.name == "A" }),
				context.toDynamic(inOuts.single { it.name == "B" })
			)
		assertThat(planted, name = "planted route").isInstanceOf<PathReservationService.ReservationResult.Success>()
		return context to (planted as PathReservationService.ReservationResult.Success).reservedBlocks
	}

	private fun run(): Run {
		val (context, planted) = plantedContext()
		val registry = context.scope.get<PathReservationRegistry>()
		val loop = ShuntingLoop(context, END_TIME)
		val perception = DefaultNetworkPerceptionPort(context, loop::getApprovedTrains)
		val queue = mockk<DispatchLoopSensorPort>()
		every { queue.getQueuedTrains() } returns listOf(QueuedTrainObservation(OWNER, "B", "A"))
		val actuator = DefaultNetworkActuatorPort(context)
		val sweeperReleases = mutableListOf<String>()
		val sweeperTailReleases = mutableListOf<String>()
		val sweeperActuator =
			object : NetworkActuatorPort by actuator {
				override fun releaseRouteDetailed(trainName: String): RouteRelease {
					sweeperReleases += trainName
					return actuator.releaseRouteDetailed(trainName)
				}
			}
		val sweeper =
			OrphanReservationSweeper(
				perceptionPort = perception,
				dispatchLoopSensorPort = queue,
				actuatorPort = sweeperActuator,
				staleAfterSimSeconds = THRESHOLD,
				partialReleaser = { trainId, blockIds ->
					sweeperTailReleases += trainId
					TailRelease(blockIds)
				},
				expiryClocks = context.getRoutingServices().getExpiryClocks()
			)
		var failedCancel: RouteRelease? = null
		var reissue: RouteRelease? = null
		val freeRegistered = mutableListOf<String>()
		val throwing = ThrowingBlockReleaseListener()
		loop.snapshotCaptureHook = perception::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				val now = currentSimulationTime()
				if (now == CANCEL_AT) {
					context.addBlockOccupancyListener(throwing)
					registry.addBlockOccupancyListener(throwing)
					failedCancel = actuator.releaseRouteDetailed(OWNER)
					context.removeBlockOccupancyListener(throwing)
					registry.removeBlockOccupancyListener(throwing)
				}
				if (now == REISSUE_AT) reissue = actuator.releaseRouteDetailed(OWNER)
				planted
					.filter { registry.getOwner(it) != null && it.getState() == TrackFacility.State.FREE }
					.forEach { freeRegistered += "$it at $now" }
				sweeper.sweep()
			}
		context.setMainProcess(loop)
		context.run()
		return Run(
			checkNotNull(failedCancel) { "the cancel never ran" },
			checkNotNull(reissue) { "the re-issue never ran" },
			sweeperReleases,
			sweeperTailReleases,
			freeRegistered,
			sweeper,
			planted,
			registry,
			context.getRoutingServices().getPathReservationService().expireStaleReservations(),
			context.getRoutingServices().getExpiryTotalsQuery()
		)
	}

	@Test
	fun `a single failed drop leaves nothing for the sweeper and the re-issued cancel frees the deferred head`() {
		val run = run()

		assertThat(run.failedCancel.deferred, name = "the failed cancel kept the approach-locked head").isTrue()
		assertThat(run.failedCancel.deferredBlockIds, name = "kept").isNotEmpty()
		assertThat(run.reissue.deferred, name = "the re-issued cancel kept nothing").isEqualTo(false)
		assertThat(run.freeRegistered, name = "blocks seen FREE and registered").isEmpty()
		run.planted.forEach { block -> assertThat(run.registry.getOwner(block), name = "owner of $block").isNull() }
		assertThat(run.sweeperReleases, name = "sweeper releases").doesNotContain(OWNER)
		assertThat(run.sweeperTailReleases, name = "sweeper tail releases").doesNotContain(OWNER)
		assertThat(
			listOf(run.sweeper.phantomActCount, run.sweeper.staleActCount, run.sweeper.partialActCount),
			name = "ORPHAN_SWEEP acts (phantom, stale, partial)"
		).containsExactly(0, 0, 0)
		assertThat(run.expired, name = "kernel expiries after the run").isEqualTo(0)
		// The kernel expiry never acted during the run either: the totals count every act of the episode, not
		// just the ones a post-run call performs.
		assertThat(run.totals.wholeHoldingExpiryActs, name = "whole-holding expiry acts in the run").isEqualTo(0)
		assertThat(run.totals.tailExpiryActs, name = "tail expiry acts in the run").isEqualTo(0)
	}

	private companion object {
		const val OWNER = "Queued train"

		/** Below the kernel's 60 s reservation TTL, so the sweeper would act first. */
		const val THRESHOLD = 20.0

		/** Control steps every 2 simulated seconds: the cancel, and the re-issue past its 1 s booking window. */
		const val CANCEL_AT = 4.0
		const val REISSUE_AT = 8.0
		const val END_TIME = 60L
	}
}
