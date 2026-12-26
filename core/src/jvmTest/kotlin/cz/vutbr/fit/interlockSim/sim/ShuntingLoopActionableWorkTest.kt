/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * `ShuntingLoop.hasActionableWork`, the predicate of the watchdog's idle-work trigger (Issue #1485, ruling R3),
 * evaluated on the simulation thread at real control steps of `shuntingLoop` (`vyhybna.xml`). The loop runs
 * with a station capacity of one and no dispatcher; each test's control step plays the dispatcher itself.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ShuntingLoopActionableWorkTest : KoinTestBase() {
	private fun singleTrackLoop(context: DefaultSimulationContext): ShuntingLoop =
		ShuntingLoop(context, endTime = END_TIME, maxConcurrentTrains = 1).also { context.setMainProcess(it) }

	@Test
	fun `a queued train is actionable work below the station capacity and not at it`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = singleTrackLoop(context)
		var belowCapacity: Boolean? = null
		var atCapacity: Boolean? = null
		loop.controlStepListener =
			ControlStepListener {
				val queued = loop.getLatestObservation().queuedTrains
				if (belowCapacity == null && queued.size >= 2) {
					belowCapacity = loop.hasActionableWork()
					loop.approveQueuedTrain(queued.first().trainId)
					// The approved train has not entered yet, so only the queue could make work: it is full.
					atCapacity = loop.hasActionableWork()
					context.stop()
				}
			}

		context.run()

		assertThat(belowCapacity, name = "two queued, none approved, capacity 1").isNotNull().isTrue()
		assertThat(atCapacity, name = "one queued, one approved, capacity 1").isNotNull().isFalse()
	}

	@Test
	fun `a train standing at a STOP signal with no route ahead is actionable work, a running or dwelling one is not`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = singleTrackLoop(context)
		val reservations = context.getRoutingServices().getPathReservationService()
		val probe = StandingProbe(loop, context, reservations)
		loop.controlStepListener = ControlStepListener { probe.onControlStep() }

		context.run()

		assertThat(probe.whileRunning, name = "the train runs on its entry route").isNotNull().isFalse()
		assertThat(probe.whileStanding, name = "the train stands at the home signal at STOP").isNotNull().isTrue()
		assertThat(probe.whileDwelling, name = "the same train dwelling there").isNotNull().isFalse()
	}

	@Test
	fun `a train standing still away from a signal is not actionable work`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = singleTrackLoop(context)
		val reservations = context.getRoutingServices().getPathReservationService()
		val probe = HaltedMidRouteProbe(loop, context, reservations)
		loop.controlStepListener = ControlStepListener { probe.onControlStep() }

		context.run()

		val distance = probe.distanceToSignalWhenHalted
		assertThat(distance, name = "the halted train's distance to the signal ahead").isNotNull()
		assertThat(requireNotNull(distance) > 1.0, name = "halted away from the signal ($distance m)").isTrue()
		assertThat(probe.velocityWhenHalted, name = "velocity after the halt").isEqualTo(0.0)
		assertThat(probe.whileHalted, name = "a train standing on its route, short of the signal").isNotNull().isFalse()
	}

	@Test
	fun `a held train with no route ahead is actionable work`() {
		// ADR part 1b O4, clause (c): the train stands at the home signal with no route ahead and dwells there,
		// so clause (b) does not count it; once the train-lifecycle port holds it, the hold table does.
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = singleTrackLoop(context)
		val port = DefaultTrainLifecyclePort(context, loop, routeTable = { RouteTable.EMPTY })
		loop.holdEvaluator = port
		val reservations = context.getRoutingServices().getPathReservationService()
		var train: Train? = null
		var wasRunning = false
		var dwellingUnheld: Boolean? = null
		var holdOutcome: HoldOutcome? = null
		var dwellingHeld: Boolean? = null
		loop.controlStepListener =
			ControlStepListener {
				val admitted = train ?: return@ControlStepListener admitFirstQueuedTrain(loop, context, reservations) { train = it }
				if (admitted.getVelocity() > 0.0) {
					wasRunning = true
				} else if (wasRunning && admitted.frontSection != null) {
					admitted.holdAtStation(DWELL_SECONDS)
					dwellingUnheld = loop.hasActionableWork()
					holdOutcome = port.hold(admitted.name, HoldRelease.OnRelease)
					dwellingHeld = loop.hasActionableWork()
					context.stop()
				}
			}

		context.run()

		assertThat(dwellingUnheld, name = "dwelling at the home signal, not held").isNotNull().isFalse()
		assertThat(holdOutcome, name = "the hold").isEqualTo(HoldOutcome.Accepted)
		assertThat(dwellingHeld, name = "dwelling at the home signal, held, no route ahead").isNotNull().isTrue()
	}

	/**
	 * Admits the first queued train with an entry route that ends at the home signal and, at the first control
	 * step at which it runs well short of that signal, halts it there (`Train.requestHalt`, velocity 0): clause
	 * (b) must not count a train that stands still away from a signal.
	 */
	private class HaltedMidRouteProbe(
		private val loop: ShuntingLoop,
		private val context: DefaultSimulationContext,
		private val reservations: PathReservationService
	) {
		private var train: Train? = null
		var whileHalted: Boolean? = null
			private set
		var distanceToSignalWhenHalted: Double? = null
			private set
		var velocityWhenHalted: Double? = null
			private set

		fun onControlStep() {
			val admitted = train ?: return admitFirstQueuedTrain(loop, context, reservations) { train = it }
			if (admitted.getVelocity() > 0.0 && admitted.distanceToSignalAhead() > MIN_HALT_DISTANCE) {
				admitted.requestHalt()
				distanceToSignalWhenHalted = admitted.distanceToSignalAhead()
				velocityWhenHalted = admitted.getVelocity()
				whileHalted = loop.hasActionableWork()
				context.stop()
			}
		}
	}

	/**
	 * Admits the first queued train with an entry route that ends at the home signal, so the train runs in
	 * and stops at that signal with no route ahead; reads the predicate while it runs, once it stands, and
	 * once a station dwell holds it there.
	 */
	private class StandingProbe(
		private val loop: ShuntingLoop,
		private val context: DefaultSimulationContext,
		private val reservations: PathReservationService
	) {
		private var train: Train? = null
		var whileRunning: Boolean? = null
			private set
		var whileStanding: Boolean? = null
			private set
		var whileDwelling: Boolean? = null
			private set

		fun onControlStep() {
			val admitted = train ?: return admitFirstQueuedTrain(loop, context, reservations) { train = it }
			if (admitted.getVelocity() > 0.0) {
				if (whileRunning == null) whileRunning = loop.hasActionableWork()
			} else if (whileRunning != null && admitted.frontSection != null) {
				whileStanding = loop.hasActionableWork()
				admitted.holdAtStation(DWELL_SECONDS)
				whileDwelling = loop.hasActionableWork()
				context.stop()
			}
		}
	}

	private companion object {
		const val END_TIME = 600L
		const val MIN_HALT_DISTANCE = 50.0

		/** Approves the first queued train and reserves its entry route to the home signal; hands it to [admitted]. */
		fun admitFirstQueuedTrain(
			loop: ShuntingLoop,
			context: DefaultSimulationContext,
			reservations: PathReservationService,
			admitted: (Train) -> Unit
		) {
			val first = loop.getLatestObservation().queuedTrains.firstOrNull() ?: return
			loop.approveQueuedTrain(first.trainId)
			val train = loop.getApprovedTrains().single()
			val entry = context.getInOuts().single { it.name == train.timetableOriginName }
			val result = reservations.reservePathToAnyNextSemaphore(train.name, entry)
			assertThat(result::class.simpleName, name = "entry route to the home signal")
				.isEqualTo(PathReservationService.ReservationResult.Success::class.simpleName)
			admitted(train)
		}

		const val DWELL_SECONDS = 30.0
	}
}
