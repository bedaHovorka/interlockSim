/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issue #2011: a signal that returns to STOP under a resumed run does not leave the train at a crawl.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isBetween
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.domain.SERVICE_BRAKING_DECELERATION_MPS2
import cz.vutbr.fit.interlockSim.domain.brakingDistanceFrom
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.testutil.ClearanceStopRun
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.TrainKinematicSample
import cz.vutbr.fit.interlockSim.testutil.assertNeverPastClearanceStopLine
import cz.vutbr.fit.interlockSim.testutil.assertStoodAtClearanceStopLine
import cz.vutbr.fit.interlockSim.testutil.assertVelocityNonIncreasingFrom
import cz.vutbr.fit.interlockSim.testutil.clearanceStopLine
import cz.vutbr.fit.interlockSim.testutil.runClearanceStopScenario
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * One train on `A -1500 m- Sem -100 m- B` and no train policy, so the engine alone drives the approach. The signal
 * starts at STOP, clears, and returns to STOP.
 *
 * The marks are relative to `T`, the speed permitted by the signal the train *passed* (the entry signal of A):
 * the new run-up goes to `T / 2` at most, and from the second STOP to the stand the train takes at most
 * `5 * s / T` seconds.
 */
@Tag("integration-test")
@DisplayName("A signal back at STOP gives a resumed train a new run-up (Issue #2011)")
class Issue2011ResumedLegStopTest : KoinTestBase() {
	/** One change of the signal: [aspect] is set at the first sample for which [at] holds. */
	private class Change(
		val aspect: Signal,
		val at: (TrainKinematicSample) -> Boolean
	) {
		var sample: TrainKinematicSample? = null
	}

	private fun run(
		passed: Signal = Signal.S80,
		changes: List<Change> = emptyList()
	): ClearanceStopRun {
		val network = TestTopologies.linearPathWithSemaphoreNetwork(APPROACH_METRES)
		val context = network.context.tracked()
		val entry = context.getInOuts().first { it.name == "A" }
		val pending = changes.toMutableList()
		return runClearanceStopScenario(
			context,
			semaphores = listOf(network.semaphore),
			endTime = END_TIME,
			samplePeriod = SAMPLE_PERIOD,
			onReserved = { entry.inSemaphore.signal = passed }
		) { _, sample ->
			// Changes whose conditions hold at one sample all happen at one simulation time.
			while (pending.isNotEmpty() && pending.first().at(sample)) {
				pending.removeAt(0).let {
					network.semaphore.signal = it.aspect
					it.sample = sample
				}
			}
		}
	}

	private fun ClearanceStopRun.from(change: Change): List<TrainKinematicSample> {
		val start = change.sample
		assertThat(start, name = "the signal changed to ${change.aspect}").isNotNull()
		return samples.filter { it.time >= checkNotNull(start).time }
	}

	private fun List<TrainKinematicSample>.assertBraked() {
		val worst = zipWithNext { a, b -> a.velocity - b.velocity }.max()
		assertThat(worst, name = "largest speed loss between two samples")
			.isLessThan(SERVICE_BRAKING_DECELERATION_MPS2 * SAMPLE_PERIOD + SPEED_TOLERANCE)
	}

	private fun List<TrainKinematicSample>.assertStandsInTime(passed: Signal) {
		val start = first()
		val stand = firstOrNull { it.velocity == 0.0 }
		assertThat(stand, name = "the stand after $start").isNotNull()
		assertThat(checkNotNull(stand).time - start.time, name = "seconds to the stand after $start")
			.isLessThanOrEqualTo(STAND_FACTOR * start.distanceToSemaphore / passed.allowedSpeed())
		assertStoodAtClearanceStopLine(last().totalDistance, APPROACH_METRES)
		assertNeverPastClearanceStopLine(this, APPROACH_METRES)
		assertBraked()
	}

	/** STOP, [cleared], STOP while the train does about 1 m/s with nearly the whole block ahead. */
	private fun slowTrainRun(
		passed: Signal,
		cleared: Signal
	): List<TrainKinematicSample> {
		val stop = Change(Signal.STOP) { it.velocity >= SLOW_SPEED }
		val run = run(passed, listOf(Change(cleared) { it.velocity >= SLOW_SPEED / 2 }, stop))
		val after = run.from(stop)
		assertThat(after.first().velocity, name = "speed at the second STOP").isLessThan(2 * SLOW_SPEED)
		return after
	}

	@Test
	fun `a slow train far from the signal runs up to half the permitted speed and stands in time`() {
		val after = slowTrainRun(passed = Signal.S80, cleared = Signal.S40)

		// The S40 was the aspect of the signal ahead, so it does not cap the run-up.
		assertThat(after.maxOf { it.velocity }, name = "top speed")
			.isBetween(Signal.S80.allowedSpeed() / 2 - SPEED_TOLERANCE, Signal.S80.allowedSpeed() / 2 + SPEED_TOLERANCE)
		val start = after.first().time
		assertThat(after.filter { it.time <= start + RUN_UP_SECONDS }.maxOf { it.velocity }, name = "speed in time")
			.isGreaterThan(RUN_UP_SPEED)
		after.assertStandsInTime(Signal.S80)
	}

	@Test
	fun `the run-up keeps to the speed of the signal passed, not to the faster aspect that came ahead`() {
		val after = slowTrainRun(passed = Signal.S40, cleared = Signal.FREE)

		assertThat(after.maxOf { it.velocity }, name = "top speed")
			.isBetween(Signal.S40.allowedSpeed() / 2 - SPEED_TOLERANCE, Signal.S40.allowedSpeed() / 2 + SPEED_TOLERANCE)
		after.assertStandsInTime(Signal.S40)
	}

	@Test
	fun `a train already above half speed is braked at once`() {
		val stop = Change(Signal.STOP) { it.velocity >= FAST_SPEED }
		val run = run(changes = listOf(Change(Signal.FREE) { it.velocity >= SLOW_SPEED }, stop))

		val after = run.from(stop)
		assertVelocityNonIncreasingFrom(after, after.first().time)
		after.assertStandsInTime(Signal.S80)
	}

	@Test
	fun `a train whose braking room is nearly gone is braked and stands before the signal`() {
		// Clear late, when the train is slow again: it speeds up towards the signal until the room is gone.
		val stop = Change(Signal.STOP) { roomLeft(it) <= ROOM_MARGIN_METRES }
		val run = run(changes = listOf(Change(Signal.S30) { it.totalDistance >= LATE_CLEAR_METRES }, stop))

		val after = run.from(stop)
		assertThat(after.first().velocity, name = "speed at the second STOP").isLessThan(Signal.S80.allowedSpeed() / 2)
		// The run-up may use the last centimetres of room, and no more.
		assertVelocityNonIncreasingFrom(after, after.first().time + 3 * SAMPLE_PERIOD)
		assertStoodAtClearanceStopLine(after.last().totalDistance, APPROACH_METRES)
		after.assertBraked()
	}

	@Test
	fun `a clear during the new run-up lets the train pass the signal`() {
		val clear = Change(Signal.S80) { it.velocity >= RUN_UP_SPEED }
		val run =
			run(
				changes =
					listOf(
						Change(Signal.S80) { it.velocity >= SLOW_SPEED / 2 },
						Change(Signal.STOP) { it.velocity >= SLOW_SPEED },
						clear
					)
			)

		val upToTheSignal = run.from(clear).filter { it.totalDistance < APPROACH_METRES }
		assertThat(upToTheSignal.minOf { it.velocity }, name = "slowest speed")
			.isGreaterThan(RUN_UP_SPEED - SPEED_TOLERANCE)
		assertThat(run.process.getTrainsExited(), name = "trains exited").isEqualTo(1)
	}

	@Test
	fun `a clear and a STOP at one simulation time leave the trajectory as it is`() {
		val undisturbed = run()
		val flicker =
			run(
				changes =
					listOf(
						Change(Signal.S40) { it.velocity >= SLOW_SPEED },
						Change(Signal.STOP) { it.velocity >= SLOW_SPEED }
					)
			)

		assertThat(flicker.samples).isEqualTo(undisturbed.samples)
	}

	/**
	 * A train held at the stop line gets a clear, a STOP [stopAfter] seconds later, and a clear [HOLD_SECONDS] after
	 * that. The train has left the place where the front holds it, so the engine must bring it to the signal, and it
	 * must pass within a normal start time after the last clear.
	 */
	private fun assertPassesAfterAStopInTheLastMetre(stopAfter: Double) {
		val network = TestTopologies.linearPathWithSemaphoreNetwork(SHORT_APPROACH_METRES)
		val context = network.context.tracked()
		var lastClear = Double.NaN
		val flicker =
			object : Process() {
				override suspend fun actions() {
					network.semaphore.signal = Signal.S40
					hold(stopAfter)
					network.semaphore.signal = Signal.STOP
					hold(HOLD_SECONDS)
					network.semaphore.signal = Signal.S40
					lastClear = time()
				}
			}
		var held = false
		val run =
			runClearanceStopScenario(
				context,
				semaphores = listOf(network.semaphore),
				endTime = SHORT_END_TIME,
				samplePeriod = SAMPLE_PERIOD
			) { _, sample ->
				if (!held && sample.velocity == 0.0 && sample.totalDistance > 0.0) {
					held = true
					Process.activate(flicker)
				}
			}

		val (before, after) = run.samples.partition { lastClear.isNaN() || it.time <= lastClear }
		assertThat(before.maxOf { it.totalDistance }, name = "farthest before the last clear")
			.isBetween(SHORT_APPROACH_METRES - POSITION_TOLERANCE, SHORT_APPROACH_METRES + POSITION_TOLERANCE)
		val passed = after.firstOrNull { it.totalDistance > SHORT_APPROACH_METRES + 1.0 }
		assertThat(passed, name = "the train past the signal").isNotNull()
		assertThat(checkNotNull(passed).time - lastClear, name = "seconds to pass the signal").isLessThan(START_SECONDS)
	}

	@Test
	fun `a STOP directly after the restart from the stop line does not strand the train`() {
		assertPassesAfterAStopInTheLastMetre(stopAfter = 1e-6)
	}

	@Test
	fun `a STOP inside the last metre after the restart does not strand the train`() {
		assertPassesAfterAStopInTheLastMetre(stopAfter = 0.01)
	}

	private fun roomLeft(sample: TrainKinematicSample): Double =
		clearanceStopLine(APPROACH_METRES) - sample.totalDistance - brakingDistanceFrom(sample.velocity)

	private companion object {
		const val APPROACH_METRES = 1500.0
		const val END_TIME = 800L
		const val SAMPLE_PERIOD = 0.05
		const val SHORT_APPROACH_METRES = 100.0
		const val SHORT_END_TIME = 120L
		const val POSITION_TOLERANCE = 1e-2
		const val HOLD_SECONDS = 20.0
		const val START_SECONDS = 10.0
		const val SLOW_SPEED = 1.0
		const val FAST_SPEED = 15.0
		const val RUN_UP_SECONDS = 60.0
		const val RUN_UP_SPEED = 5.0

		/** From the second STOP to the stand at most this many times distance / speed of the signal passed. */
		const val STAND_FACTOR = 5.0
		const val LATE_CLEAR_METRES = 1485.0

		/** More than the braking room that one sample of the resumed run uses up (about 0.8 m at 7 m/s and 4 m/s²). */
		const val ROOM_MARGIN_METRES = 1.0
		const val SPEED_TOLERANCE = 0.1
	}
}
