/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issue #2011: the train policy leaves the approach to a STOP signal to the engine.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.each
import assertk.assertions.isBetween
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.domain.SERVICE_BRAKING_DECELERATION_MPS2
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultTrainActuatorPort
import cz.vutbr.fit.interlockSim.testutil.ClearanceStopRun
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.TrainKinematicSample
import cz.vutbr.fit.interlockSim.testutil.assertStoodAtClearanceStopLine
import cz.vutbr.fit.interlockSim.testutil.clearanceStopLine
import cz.vutbr.fit.interlockSim.testutil.runClearanceStopScenario
import cz.vutbr.fit.interlockSim.testutil.trainPerceptionReading
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * One train on `A -1500 m- Sem -100 m- B` with the signal at STOP, and the default train policy applied every two
 * seconds, as the synchronous dispatcher applies it at each control step.
 */
@Tag("integration-test")
@DisplayName("The policy leaves the approach to a distant STOP to the engine (Issue #2011)")
class Issue2011PolicyApproachTest : KoinTestBase() {
	private val network by lazy { TestTopologies.linearPathWithSemaphoreNetwork(APPROACH_METRES) }
	private val policy = AlgorithmicTrainDecisionPolicy()

	private fun run(
		endTime: Long = END_TIME,
		onReserved: (List<DynamicTrackBlock>) -> Unit = {},
		onDecision: () -> Unit = {},
		onSample: (Train, TrainKinematicSample) -> Unit = { _, _ -> }
	): ClearanceStopRun {
		var nextDecision = 0.0
		return runClearanceStopScenario(
			network.context.tracked(),
			semaphores = listOf(network.semaphore),
			endTime = endTime,
			samplePeriod = SAMPLE_PERIOD,
			onReserved = onReserved
		) { train, sample ->
			if (sample.time >= nextDecision) {
				nextDecision = sample.time + CONTROL_STEP_SECONDS
				decideFor(train)
				onDecision()
			}
			onSample(train, sample)
		}
	}

	private fun decideFor(train: Train) {
		val reading =
			trainPerceptionReading(
				signalAhead = train.signalAheadAspect,
				distanceToSignal = train.distanceToSignalAhead(),
				speedLimit = train.currentSpeedLimitMps,
				velocity = train.getVelocity()
			)
		ReactiveTrainActuator.applyDecision(policy.decide(reading), DefaultTrainActuatorPort(train))
	}

	/**
	 * The engine brakes the train, and nothing stops it at once. Checked up to the clearance line only: without an
	 * onward route the train is sent on over the last metre ([Train] waives the clearance), and it stops at the signal
	 * from about 3 m/s. That rule is older than Issue #2011, and the policy has no part in it.
	 */
	private fun ClearanceStopRun.assertBrakedByTheEngine() {
		val approach = samples.takeWhile { it.totalDistance < clearanceStopLine(APPROACH_METRES) - CLEARANCE_SLACK_METRES }
		val worst = approach.zipWithNext { a, b -> a.velocity - b.velocity }.max()
		assertThat(worst, name = "largest speed loss between two samples")
			.isLessThan(SERVICE_BRAKING_DECELERATION_MPS2 * SAMPLE_PERIOD + SPEED_TOLERANCE)
	}

	@Test
	fun `the train runs up, brakes and stands a clearance before the signal`() {
		val run = run()

		val moving = run.samples.dropWhile { it.velocity == 0.0 }
		assertThat(moving, name = "samples after the start").isNotEmpty()
		val start = moving.first().time
		assertThat(
			moving.filter { it.time <= start + RUN_UP_SECONDS }.maxOf { it.velocity },
			name = "fastest speed in the first $RUN_UP_SECONDS s"
		).isGreaterThan(RUN_UP_SPEED)
		val stand = moving.first { it.velocity == 0.0 }
		assertThat(stand.time - start, name = "seconds from start to stand")
			.isLessThanOrEqualTo(STAND_FACTOR * APPROACH_METRES / PASSED_SIGNAL.allowedSpeed())
		assertStoodAtClearanceStopLine(run.train.totalDistance, APPROACH_METRES)
		run.assertBrakedByTheEngine()
	}

	/**
	 * STOP, [cleared], STOP at about 1 m/s with a policy command between the two changes, so that the command, and
	 * not the engine's own resume, drives the train when the signal returns to STOP.
	 */
	private fun assertRunsUpToHalfOf(
		passed: Signal,
		cleared: Signal
	) {
		val entry = network.context.getInOuts().first { it.name == "A" }
		var decisions = 0
		var decisionsAtClear = -1
		var stoppedAt: TrainKinematicSample? = null
		val run =
			run(
				endTime = LONG_END_TIME,
				onReserved = { entry.inSemaphore.signal = passed },
				onDecision = { decisions++ }
			) { _, sample ->
				if (decisionsAtClear < 0 && sample.velocity >= SLOW_SPEED) {
					network.semaphore.signal = cleared
					decisionsAtClear = decisions
				} else if (stoppedAt == null && decisionsAtClear in 0..<decisions) {
					network.semaphore.signal = Signal.STOP
					stoppedAt = sample
				}
			}

		val stop = checkNotNull(stoppedAt) { "the signal never returned to STOP" }
		val half = passed.allowedSpeed() / 2
		assertThat(stop.velocity, name = "speed at the second STOP, below half speed").isLessThan(half)
		val after = run.samples.filter { it.time >= stop.time }
		assertThat(after.maxOf { it.velocity }, name = "top speed after the second STOP")
			.isBetween(half - SPEED_TOLERANCE, half + SPEED_TOLERANCE)
		assertThat(after.first { it.velocity == 0.0 }.time - stop.time, name = "seconds from the second STOP to the stand")
			.isLessThanOrEqualTo(STAND_FACTOR * stop.distanceToSemaphore / passed.allowedSpeed())
		assertStoodAtClearanceStopLine(run.train.totalDistance, APPROACH_METRES)
		run.assertBrakedByTheEngine()
	}

	@Test
	fun `after a policy command a second STOP keeps the train to half the speed of the slow signal passed`() {
		assertRunsUpToHalfOf(passed = Signal.S40, cleared = Signal.FREE)
	}

	@Test
	fun `after a policy command for a slow aspect ahead a second STOP still allows half the speed of the signal passed`() {
		assertRunsUpToHalfOf(passed = Signal.S80, cleared = Signal.S30)
	}

	@Test
	fun `a route released under the moving train keeps its section and brings it to the signal`() {
		val reservations = network.context.getRoutingServices().getPathReservationService()
		lateinit var route: List<DynamicTrackBlock>
		var released = false
		val approachHeld = mutableListOf<Boolean>()
		val run =
			run(onReserved = { route = it }) { train, sample ->
				if (!released && sample.totalDistance > RELEASE_AT_METRES) {
					assertThat(sample.velocity, name = "speed at the release").isGreaterThan(RUN_UP_SPEED)
					val release = reservations.releasePathDetailed(train.name)
					released = true
					assertThat(release.released, name = "freed sections").isEqualTo(route.drop(1))
				}
				if (released) approachHeld += route.first() in reservations.getReservedBlocks(train.name)
			}

		assertThat(released, name = "the route was released on the way").isTrue()
		assertThat(network.semaphore.signal, name = "aspect").isEqualTo(Signal.STOP)
		assertThat(approachHeld, name = "the section up to the signal belongs to the train").each { it.isTrue() }
		assertThat(run.train.totalDistance, name = "distance travelled")
			.isBetween(APPROACH_METRES - POSITION_TOLERANCE, APPROACH_METRES + POSITION_TOLERANCE)
		assertThat(run.process.getTrainsExited(), name = "trains exited").isEqualTo(0)
		run.assertBrakedByTheEngine()
	}

	private companion object {
		const val APPROACH_METRES = 1500.0
		const val RELEASE_AT_METRES = 400.0
		const val END_TIME = 400L
		const val LONG_END_TIME = 800L
		const val SLOW_SPEED = 0.5
		const val SAMPLE_PERIOD = 0.05
		const val CONTROL_STEP_SECONDS = 2.0
		const val RUN_UP_SECONDS = 60.0
		const val RUN_UP_SPEED = 5.0

		/** The entry signal of A, lower than the track limit: the speed the approach is based on. */
		val PASSED_SIGNAL = Signal.S80

		/** From the start to the stand at most this many times distance / that speed. */
		const val STAND_FACTOR = 5.0
		const val POSITION_TOLERANCE = 1e-2
		const val CLEARANCE_SLACK_METRES = 0.1
		const val SPEED_TOLERANCE = 0.1
	}
}
