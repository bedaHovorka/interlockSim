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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.EmergencyChannel
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.context.navigation.HeldSignalMarks
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.armCommandExecution
import cz.vutbr.fit.interlockSim.testutil.withLogOf
import org.junit.jupiter.api.Test

/**
 * `EmergencyStopLatchTest` (ruling E7 on #1484): a STOP of the emergency channel is latched. The system does not lift
 * it by itself: route setting of the already-owned continuation from it, the train's own re-reservation and the end of
 * a hold leave it at STOP. The commit of a dispatcher route set from the signal lifts it before the route is
 * configured, and a refused one leaves it set; the run end clears every latch.
 */
class EmergencyStopLatchTest : EmergencyChannelFixture() {
	/** An entered route `A -> B` whose emergency cancel stopped `zA`. */
	private fun stoppedAtZa() {
		val (routeId, blocks) = route("A", "B")
		stand(blocks.first())
		emergencyCancel(routeId)
		check(signal("zA").signal == Signal.STOP && marks.isEmergencyStopped(signal("zA"))) { "zA not latched" }
	}

	@Test
	fun `the already-owned continuation and the train's own re-reservation leave the signal at STOP`() {
		stoppedAtZa()

		service.reservePath(TRAIN, signal("zA"), inOutNamed("B"))

		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
		assertThat(marks.isEmergencyStopped(signal("zA"))).isTrue()
	}

	/**
	 * The hold end reaches `HoldWorld.reclearForRoute`: a route through `zA` is set during the hold, so route
	 * setting withholds its clearing and the end of the hold tries to clear `zA` again. Only the latch keeps it at
	 * STOP (the `isProceedWithheld` guard of `EnvHoldWorld.reclearForRoute`).
	 */
	@Test
	fun `the end of a hold does not lift the latch`() {
		stoppedAtZa()
		holdPort.hold(TRAIN, HoldRelease.OnRelease)
		service.reservePath(TRAIN, signal("zA"), inOutNamed("B"))
		check(marks.proceedSuppressedDuringHold(signal("zA"))) { "no clearing of zA withheld during the hold" }

		val warnings = mutableListOf<String>()
		withLogOf(DefaultTrainLifecyclePort::class.java.name, Level.WARN) { appender ->
			holdPort.releaseHold(TRAIN)
			appender.list.filter { it.level == Level.WARN }.mapTo(warnings) { it.formattedMessage }
		}

		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
		assertThat(marks.isEmergencyStopped(signal("zA"))).isTrue()
		assertThat(warnings.single(), name = "the WARN names the latch").contains("emergency")
	}

	@Test
	fun `a refused dispatcher route set from the signal leaves the latch set`() {
		stoppedAtZa()

		val result =
			executor.execute(
				LowLevelCommand.SetRoute(OTHER, "zA", "B", null, null, author = ActionAuthor.LLM, parentSeq = 0L),
				snapshotTick = 2L,
				drainTick = 2L
			)

		assertThat((result as CommitResult.RouteRequested).result is RouteRequestResult.Reserved, name = "granted")
			.isFalse()
		assertThat(marks.isEmergencyStopped(signal("zA")), name = "still latched").isTrue()
		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
	}

	@Test
	fun `a refused train route request from the signal leaves the latch set`() {
		stoppedAtZa()

		val result =
			executor.execute(
				LowLevelCommand.RequestTrainRoute(OTHER, "zA", "B", author = ActionAuthor.LLM, parentSeq = 0L),
				snapshotTick = 2L,
				drainTick = 2L
			)

		assertThat((result as CommitResult.RouteRequested).result is RouteRequestResult.Reserved, name = "granted")
			.isFalse()
		assertThat(marks.isEmergencyStopped(signal("zA")), name = "still latched").isTrue()
		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
	}

	@Test
	fun `a route request that throws from the signal leaves the latch set and the signal at STOP`() {
		stoppedAtZa()

		assertFailure {
			executor.execute(
				LowLevelCommand.RequestTrainRoute(" ", "zA", "B", author = ActionAuthor.LLM, parentSeq = 0L),
				snapshotTick = 2L,
				drainTick = 2L
			)
		}.isInstanceOf<IllegalArgumentException>()

		assertThat(marks.isEmergencyStopped(signal("zA")), name = "still latched after the failure").isTrue()
		assertThat(signal("zA").signal).isEqualTo(Signal.STOP)
	}

	@Test
	fun `a dispatcher route set from the signal lifts the latch before the route is configured`() {
		stoppedAtZa()

		executor.execute(
			LowLevelCommand.SetRoute(TRAIN, "zA", "B", null, null, author = ActionAuthor.LLM, parentSeq = 0L),
			snapshotTick = 2L,
			drainTick = 2L
		)

		assertThat(marks.isEmergencyStopped(signal("zA"))).isFalse()
		assertThat(signal("zA").signal.isAllowing(), name = "zA cleared by the route").isTrue()
	}

	/**
	 * Issue #1615 (the E7 window): the emergency queue is drained first, so a regular route command of the SAME drain
	 * meets the latch the emergency cancel has just set. It did not set it, so it cannot lift it: the latch stays and
	 * the signal stays at STOP. Run through the real [LowLevelDrain] with both queues.
	 */
	@Test
	fun `a regular route command of the drain that set the latch does not lift it`() {
		val (routeId, blocks) = route("A", "B")
		stand(blocks.first())
		val emergencyQueue = EmergencyCommandQueue { 1L }
		val queue = LowLevelCommandQueue()
		val drain = LowLevelDrain(queue, executor, emergency = EmergencyChannel(emergencyQueue, executor))
		emergencyQueue.post(LowLevelCommand.EmergencyCancel(routeId, ActionAuthor.LLM, 0L), EmergencyCycle(1L, 1L, 1L))
		queue.post(
			LowLevelBatch(
				1L,
				1L,
				1L,
				listOf(LowLevelCommand.SetRoute(TRAIN, "zA", "B", null, null, author = ActionAuthor.LLM, parentSeq = 0L))
			)
		)

		val commits = drain.drainAt(1L)

		assertThat(marks.isEmergencyStopped(signal("zA")), name = "latch of the emergency cancel").isTrue()
		assertThat(signal("zA").signal, name = "aspect of zA").isEqualTo(Signal.STOP)
		assertThat(
			commits.filter { it.command is LowLevelCommand.SetRoute }.single().result,
			name = "the SetRoute commit after the refused lift"
		).isInstanceOf<CommitResult.RouteRequested>()
	}

	/**
	 * The mirror: the same regular command one drain later lifts the latch (ruling E7), the stamp is not permanent.
	 * The direct-executor twin above covers the same lift; this one only pins it through the drain wiring, a
	 * deliberate symmetry (Issue #1615 review).
	 */
	@Test
	fun `the same regular route command one drain later lifts the latch`() {
		stoppedAtZa()
		val queue = LowLevelCommandQueue()
		val drain = LowLevelDrain(queue, executor)
		queue.post(
			LowLevelBatch(
				2L,
				2L,
				2L,
				listOf(LowLevelCommand.SetRoute(TRAIN, "zA", "B", null, null, author = ActionAuthor.LLM, parentSeq = 0L))
			)
		)

		drain.drainAt(2L)

		assertThat(marks.isEmergencyStopped(signal("zA")), name = "latch").isFalse()
	}

	@Test
	fun `the run end clears every latch`() {
		val loop = ShuntingLoop(simulationContext, END_TIME)
		loop.armCommandExecution(simulationContext, RouteTable.EMPTY, actuator)
		loop.controlStepListener = ControlStepListener {}
		marks.markEmergencyStopped(signal("zB"), HeldSignalMarks.UNSTAMPED)
		simulationContext.setMainProcess(loop)

		simulationContext.run()

		assertThat(marks.isEmergencyStopped(signal("zB"))).isFalse()
	}

	/**
	 * Issue #1484 review: a post still queued at the run end belongs to the run that ended and is abandoned with
	 * it, so the next run's first drain executes nothing of the earlier run.
	 */
	@Test
	fun `the run end abandons the emergency posts still queued`() {
		val loop = ShuntingLoop(simulationContext, END_TIME)
		val arm = loop.armCommandExecution(simulationContext, RouteTable.EMPTY, actuator)
		loop.controlStepListener = ControlStepListener {}
		arm.emergencyQueue.post(LowLevelCommand.EmergencyHold(TRAIN, ActionAuthor.LLM, 0L))
		assertThat(arm.emergencyQueue.pendingPosts(), name = "queued before the run").isEqualTo(1)
		simulationContext.setMainProcess(loop)

		simulationContext.run()

		assertThat(arm.emergencyQueue.pendingPosts(), name = "queued after the run end").isEqualTo(0)
	}

	private companion object {
		const val END_TIME = 4L

		/** A second train: its route over `T1`'s blocks is refused. */
		const val OTHER = "T2"
	}
}
