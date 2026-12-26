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
import assertk.assertions.isBetween
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.LiftedStackFixture
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The orphan sweeper's holding clocks C4 and C5 after a route renewal (Issue #1589 row (b); command-model ADR part 1b
 * §1b.2): a renewal by id through the actuator port ([DefaultNetworkActuatorPort.renewRouteById]) restarts the clocks
 * of the owner's holding through the context's `ExpiryClocks`, the seam a hold stops them through (#1484), and the
 * sweeper reads that seam. No second mechanism: the sweeper is wired as `ExampleRegistry.wireDispatcherAgent` wires it
 * (`expiryClocks = context.getRoutingServices().getExpiryClocks()`), on a running `shuntingLoop`.
 *
 * A route `A -> B` is planted before the run for a queued owner (the sweeper's queue port reports it), and the sweeper
 * runs in each control step after a renewal that step may carry. Its threshold is below the kernel's 60 s TTL, so the
 * sweeper, not the kernel expiry, acts. After a renewal at t the sweeper does not act before t + threshold, and it
 * acts at the first sweep after it when nothing else happens; the unrenewed twin acts a threshold after its first
 * sweep.
 *
 * - **C4** (`evaluateKnownTrain`): the whole un-travelled route; the sweeper cancels it through the actuator port.
 * - **C5** (`evaluateOccupyingTrain`): the owner stands on part of its route and holds the rest un-travelled. The
 *   perception shows the route's first block OCCUPIED by the owner (a standing train, which the kernel's own clocks do
 *   not see here); the partial releaser records when the sweeper calls it.
 */
class OrphanReservationSweeperRenewalClockTest : DispatcherKoinTestBase() {
	/** When the sweeper first acted in a run, or `null`. */
	private class SweepRun(
		val actedAt: Double?
	)

	private fun plantedContext(): DefaultSimulationContext {
		val context = LiftedStackFixture().loadShuntingLoopContext().tracked()
		val inOuts = context.getInOuts()
		val planted =
			context.getRoutingServices().getPathReservationService().reservePath(
				OWNER,
				context.toDynamic(inOuts.single { it.name == "A" }),
				context.toDynamic(inOuts.single { it.name == "B" })
			)
		assertThat(planted, name = "planted route").isInstanceOf<PathReservationService.ReservationResult.Success>()
		return context
	}

	/** The perception of [context], with the first block of the owner's route shown OCCUPIED when [standing]. */
	private fun perceptionOf(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		standing: Boolean
	): Pair<DefaultNetworkPerceptionPort, NetworkPerceptionPort> {
		val real = DefaultNetworkPerceptionPort(context, loop::getApprovedTrains)
		if (!standing) return real to real
		val shown =
			object : NetworkPerceptionPort by real {
				override fun snapshot(): SimulationSnapshot {
					val snapshot = real.snapshot()
					val head = snapshot.blocks.firstOrNull { it.trainId == OWNER } ?: return snapshot
					return snapshot.copy(
						blocks = snapshot.blocks.map { if (it == head) it.copy(state = TrackFacility.State.OCCUPIED) else it }
					)
				}
			}
		return real to shown
	}

	private fun run(
		renewAt: Double?,
		standing: Boolean
	): SweepRun {
		val context = plantedContext()
		val loop = ShuntingLoop(context, END_TIME)
		val (real, shown) = perceptionOf(context, loop, standing)
		val queue = mockk<DispatchLoopSensorPort>()
		every { queue.getQueuedTrains() } returns listOf(QueuedTrainObservation(OWNER, "B", "A"))
		val actuator = DefaultNetworkActuatorPort(context)
		var tailReleasedAt: Double? = null
		val sweeper =
			OrphanReservationSweeper(
				perceptionPort = shown,
				dispatchLoopSensorPort = queue,
				actuatorPort = actuator,
				staleAfterSimSeconds = THRESHOLD,
				partialReleaser = { _, blockIds ->
					tailReleasedAt = tailReleasedAt ?: currentSimulationTime()
					TailRelease(blockIds)
				},
				expiryClocks = context.getRoutingServices().getExpiryClocks()
			)
		val routeId = "R${context.scope.get<PathReservationRegistry>().heldRoutes().single().id}"
		var staleReleasedAt: Double? = null
		loop.snapshotCaptureHook = real::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				val now = currentSimulationTime()
				if (renewAt != null && now == renewAt) {
					assertThat(actuator.renewRouteById(routeId).clocksRestarted, name = "clocks restarted").isTrue()
				}
				sweeper.sweep()
				if (staleReleasedAt == null && sweeper.staleReleaseCount > 0) staleReleasedAt = now
			}
		context.setMainProcess(loop)
		context.run()
		return SweepRun(if (standing) tailReleasedAt else staleReleasedAt)
	}

	private fun actedAt(
		renewAt: Double?,
		standing: Boolean
	): Double = checkNotNull(run(renewAt, standing).actedAt) { "the sweeper never acted" }

	@Test
	fun `C4 a renewed un-travelled route is not reclaimed before a threshold after the renewal, and is after it`() {
		assertThat(actedAt(renewAt = RENEW_AT, standing = false), name = "reclaimed at")
			.isBetween(RENEW_AT + THRESHOLD, RENEW_AT + THRESHOLD + SWEEP_PERIOD)
	}

	@Test
	fun `C4 the unrenewed twin is reclaimed a threshold after its first sweep`() {
		assertThat(actedAt(renewAt = null, standing = false), name = "reclaimed at")
			.isBetween(THRESHOLD, THRESHOLD + 2 * SWEEP_PERIOD)
	}

	@Test
	fun `C5 a renewed standing train's tail is not reclaimed before a threshold after the renewal, and is after it`() {
		assertThat(actedAt(renewAt = RENEW_AT, standing = true), name = "tail reclaimed at")
			.isBetween(RENEW_AT + THRESHOLD, RENEW_AT + THRESHOLD + SWEEP_PERIOD)
	}

	@Test
	fun `C5 the unrenewed twin's tail is reclaimed a threshold after its first sweep`() {
		assertThat(actedAt(renewAt = null, standing = true), name = "tail reclaimed at")
			.isBetween(THRESHOLD, THRESHOLD + 2 * SWEEP_PERIOD)
	}

	private companion object {
		const val OWNER = "Queued train"

		/** Below the kernel's 60 s reservation TTL, so the sweeper acts first. */
		const val THRESHOLD = 20.0

		/** A control step's time, after the first sweeps have stamped the holding. */
		const val RENEW_AT = 16.0

		/** `ShuntingLoop` runs its control step every 2 simulated seconds. */
		const val SWEEP_PERIOD = 2.0
		const val END_TIME = 60L
	}
}
