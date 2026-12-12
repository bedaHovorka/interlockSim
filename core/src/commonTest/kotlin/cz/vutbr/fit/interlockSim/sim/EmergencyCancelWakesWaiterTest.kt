/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.NetworkCommandExecutor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.EnvEmergencyWorld
import cz.vutbr.fit.interlockSim.ports.EnvHoldWorld
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import kotlin.test.Test

/**
 * An emergency cancel wakes a waiting train (Issue #1484; the pattern of
 * `BlockReleasePathWakeTest.cancelRouteReleaseWakesTheWaiterOnTheCallThatFreesTheRoute`): it frees the route through
 * the same chain release as `cancel_route`, so every freed section sends its `BlockReleased` and the waiting train's
 * retry runs at the instant of the release.
 *
 * On the linear track `A -[b1]- Sem -[b2]- B`, a holder (no train process) holds the whole `A -> B` route. One train
 * wants `A -> B`; its first attempt (t=2) is refused. The holder's entry signal shows proceed for b1, so the first
 * emergency cancel puts it to STOP and approach-locks b1 (nothing freed); the one after the booking window frees the
 * route and wakes the waiter.
 */
class EmergencyCancelWakesWaiterTest : CommonKoinTestBase() {
	private companion object {
		const val HOLDER: String = "holder"
		const val END_TIME: Long = 200L
		const val TRAIN_LENGTH: Double = 20.0
		const val FIRST_ATTEMPT: Double = 2.0
		const val RELEASE_AT: Double = 5.5
		const val SECOND_RELEASE_AT: Double = 9.5
	}

	@Test
	fun `an emergency cancel wakes the waiter on the call that frees the route`() {
		val ctx: DefaultSimulationContext =
			TestTopologies
				.linearPathWithSemaphoreSimulation(
					semaphoreAllowing = true
				).tracked()
		val service: PathReservationService = ctx.getRoutingServices().getPathReservationService()
		val inOuts: List<DynamicInOut> = ctx.getInOuts().toList()
		val held = service.reservePath(HOLDER, inOuts.first { it.name == "A" }, inOuts.first { it.name == "B" })
		check(held is PathReservationService.ReservationResult.Success) { "holder route refused: $held" }
		val routeId = "R${checkNotNull(held.routeId)}"
		val actuator = DefaultNetworkActuatorPort(ctx)
		val executor =
			NetworkCommandExecutor(
				actuator,
				admitTrain = {},
				emergencyWorld = EnvEmergencyWorld(ctx, EnvHoldWorld(ctx, { emptyList() }, actuator))
			)
		val cancel = { executor.executeEmergency(LowLevelCommand.EmergencyCancel(routeId, ActionAuthor.LLM, 0L), 0L) }
		var heldAfterFirstCall = -1

		val attempts = AttemptRecordingService(service)
		val loop =
			ScriptedMultiTrainLoop(
				ctx,
				endTime = END_TIME,
				trainSpecs = listOf(MultiTrainLoop.TrainSpec("A", "B", inTime = 0.0, length = TRAIN_LENGTH)),
				pathReservationService = attempts,
				steps =
					listOf(
						RELEASE_AT to {
							cancel()
							heldAfterFirstCall = service.getReservedBlocks(HOLDER).size
						},
						SECOND_RELEASE_AT to { cancel() }
					)
			)
		ctx.setMainProcess(loop)
		ctx.run()

		val first = attempts.attempts.first()
		assertThat(first.time, name = "first attempt").isEqualTo(FIRST_ATTEMPT)
		assertThat(first.granted, name = "first attempt granted").isEqualTo(false)
		assertThat(heldAfterFirstCall, name = "blocks held after the deferring call").isEqualTo(2)
		assertThat(loop.getRetryActivationTimes(), name = "retry activations").containsExactly(SECOND_RELEASE_AT)
		assertThat(attempts.attempts.firstOrNull { it.granted }?.time, name = "grant").isEqualTo(SECOND_RELEASE_AT)
	}
}
