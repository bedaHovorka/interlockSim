/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit tests for SimulationRunner (Issue #188)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isCloseTo
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.HOLD_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.pacedGapNanos
import cz.vutbr.fit.interlockSim.testutil.useMaxSpeedPacedClocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.beans.PropertyChangeEvent
import java.beans.PropertyChangeListener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@DisplayName("SimulationRunner")
class SimulationRunnerTest {
	private lateinit var context: SimulationContext
	private lateinit var runner: SimulationRunner

	@BeforeEach
	fun setUp() {
		context = mockk(relaxed = true)
		runner = SimulationRunner(context)
	}

	@Test
	@DisplayName("defaults: speedMultiplier=1.0, stepTimeDelta=1.0, isPaused=false, not running")
	fun defaults() {
		assertThat(runner.speedMultiplier).isEqualTo(1.0)
		assertThat(runner.stepTimeDelta).isEqualTo(1.0)
		assertThat(runner.isPaused).isFalse()
		assertThat(runner.isRunning()).isFalse()
	}

	@Test
	@DisplayName("throttleAt rejects a rate that is not positive (Issue #1618)")
	fun throttleAtRejectsNonPositiveRate() {
		// Without the check a zero rate sleeps for ever; the default timeout of a test method ends it.
		assertThrows(IllegalArgumentException::class.java) { runner.throttleAt(2.0, 0.0) }
		assertThrows(IllegalArgumentException::class.java) { runner.throttleAt(2.0, -0.5) }
	}

	@Test
	@DisplayName("speed 0.09 below lower bound throws")
	fun speedBelowLowerBoundThrows() {
		assertThrows(IllegalArgumentException::class.java) { runner.speedMultiplier = 0.09 }
	}

	@Test
	@DisplayName("speed 0.1 accepted (inclusive lower bound)")
	fun speedLowerBoundAccepted() {
		runner.speedMultiplier = 0.1
		assertThat(runner.speedMultiplier).isEqualTo(0.1)
	}

	@Test
	@DisplayName("speed 1.0 accepted")
	fun speedOneAccepted() {
		runner.speedMultiplier = 1.0
		assertThat(runner.speedMultiplier).isEqualTo(1.0)
	}

	@Test
	@DisplayName("speed 100.0 accepted (inclusive upper bound)")
	fun speedUpperBoundAccepted() {
		runner.speedMultiplier = 100.0
		assertThat(runner.speedMultiplier).isEqualTo(100.0)
	}

	@Test
	@DisplayName("speed 100.1 above upper bound throws")
	fun speedAboveUpperBoundThrows() {
		assertThrows(IllegalArgumentException::class.java) { runner.speedMultiplier = 100.1 }
	}

	@Test
	@DisplayName("currentSpeedMultiplier reflects speedMultiplier (Issue #926)")
	fun currentSpeedMultiplierReflectsSpeedMultiplier() {
		runner.speedMultiplier = 2.5
		assertThat(runner.currentSpeedMultiplier()).isEqualTo(2.5)
	}

	@Test
	@DisplayName("stepTimeDelta below 0.001 throws")
	fun stepTimeDeltaBelowLowerBoundThrows() {
		assertThrows(IllegalArgumentException::class.java) { runner.stepTimeDelta = 0.0009 }
	}

	@Test
	@DisplayName("stepTimeDelta 0.001 accepted (inclusive lower bound)")
	fun stepTimeDeltaLowerBoundAccepted() {
		runner.stepTimeDelta = 0.001
		assertThat(runner.stepTimeDelta).isEqualTo(0.001)
	}

	@Test
	@DisplayName("stepTimeDelta 60.0 accepted (inclusive upper bound)")
	fun stepTimeDeltaUpperBoundAccepted() {
		runner.stepTimeDelta = 60.0
		assertThat(runner.stepTimeDelta).isEqualTo(60.0)
	}

	@Test
	@DisplayName("stepTimeDelta above 60.0 throws")
	fun stepTimeDeltaAboveUpperBoundThrows() {
		assertThrows(IllegalArgumentException::class.java) { runner.stepTimeDelta = 60.1 }
	}

	@Test
	@DisplayName("PropertyChangeListener fires on speedMultiplier change with old/new values")
	fun speedChangeFiresListener() {
		val events = mutableListOf<PropertyChangeEvent>()
		runner.addPropertyChangeListener(SimulationRunner.PROP_SPEED_MULTIPLIER, PropertyChangeListener { events.add(it) })

		runner.speedMultiplier = 2.5

		assertThat(events.size).isEqualTo(1)
		val evt = events[0]
		assertThat(evt.propertyName).isEqualTo(SimulationRunner.PROP_SPEED_MULTIPLIER)
		assertThat(evt.oldValue as Double).isEqualTo(1.0)
		assertThat(evt.newValue as Double).isEqualTo(2.5)
	}

	@Test
	@DisplayName("speed listener not fired when value unchanged")
	fun speedUnchangedDoesNotFire() {
		val events = mutableListOf<PropertyChangeEvent>()
		runner.addPropertyChangeListener(PropertyChangeListener { events.add(it) })

		runner.speedMultiplier = 1.0 // same as default

		assertThat(events.size).isEqualTo(0)
	}

	@Test
	@DisplayName("PropertyChangeListener fires on isPaused change")
	fun pausedChangeFiresListener() {
		val events = mutableListOf<PropertyChangeEvent>()
		runner.addPropertyChangeListener(SimulationRunner.PROP_IS_PAUSED, PropertyChangeListener { events.add(it) })

		runner.isPaused = true

		assertThat(events.size).isEqualTo(1)
		assertThat(events[0].oldValue as Boolean).isFalse()
		assertThat(events[0].newValue as Boolean).isTrue()
	}

	@Test
	@DisplayName("isPaused unchanged does not fire")
	fun pausedUnchangedDoesNotFire() {
		val events = mutableListOf<PropertyChangeEvent>()
		runner.addPropertyChangeListener(PropertyChangeListener { events.add(it) })

		runner.isPaused = false // same as default

		assertThat(events.size).isEqualTo(0)
	}

	@Test
	@DisplayName("requestResume clears an active pause")
	fun requestResumeClearsPause() {
		runner.requestPause()

		assertThat(runner.isPaused).isTrue()

		runner.requestResume()

		assertThat(runner.isPaused).isFalse()
	}

	@Test
	@DisplayName("requestResume while not paused is a harmless no-op")
	fun requestResumeWhileNotPausedIsNoOp() {
		runner.requestResume() // fresh runner, never paused

		assertThat(runner.isPaused).isFalse()
	}

	@Test
	@DisplayName("removePropertyChangeListener stops notifications")
	fun removeListener() {
		val events = mutableListOf<PropertyChangeEvent>()
		val listener = PropertyChangeListener { events.add(it) }
		runner.addPropertyChangeListener(listener)
		runner.speedMultiplier = 2.0
		runner.removePropertyChangeListener(listener)
		runner.speedMultiplier = 3.0

		assertThat(events.size).isEqualTo(1)
	}

	@Test
	@DisplayName("start invokes context.run on background thread")
	fun startInvokesContextRun() {
		val started = CountDownLatch(1)
		val finish = CountDownLatch(1)
		every { context.run(ofType<SimulationController>()) } answers {
			started.countDown()
			finish.await(HOLD_GUARD_SECONDS, TimeUnit.SECONDS)
		}

		try {
			runner.start()
			assertThat(started.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
			assertThat(runner.isRunning()).isTrue()
		} finally {
			finish.countDown()
		}
		runner.stop()
		verify { context.run(ofType<SimulationController>()) }
	}

	@Test
	@DisplayName("start is idempotent while thread alive")
	fun startIdempotent() {
		val started = CountDownLatch(1)
		val finish = CountDownLatch(1)
		every { context.run(ofType<SimulationController>()) } answers {
			started.countDown()
			finish.await(HOLD_GUARD_SECONDS, TimeUnit.SECONDS)
		}

		try {
			runner.start()
			assertThat(started.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
			runner.start() // second call — should not invoke context.run again
			runner.start()
		} finally {
			finish.countDown()
		}
		runner.stop()
		verify(exactly = 1) { context.run(ofType<SimulationController>()) }
	}

	@Test
	@DisplayName("stop on never-started runner is safe")
	fun stopIdempotentOnUnstarted() {
		runner.stop() // no exception
		runner.stop()
		assertThat(runner.isRunning()).isFalse()
	}

	@Test
	@DisplayName("stop interrupts sim thread and terminates it")
	fun stopInterruptsSimThread() {
		val started = CountDownLatch(1)
		val interrupted = CountDownLatch(1)
		every { context.run(ofType<SimulationController>()) } answers {
			started.countDown()
			try {
				Thread.sleep(60_000)
			} catch (e: InterruptedException) {
				interrupted.countDown()
				Thread.currentThread().interrupt()
			}
		}

		runner.start()
		assertThat(started.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
		runner.stop()

		assertThat(interrupted.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
	}

	@Test
	@DisplayName("awaitIfPaused blocks while paused and resumes on unpause")
	fun pauseThenResume() {
		runner.isPaused = true

		val reachedWait = CountDownLatch(1)
		val resumed = CountDownLatch(1)
		val waiter =
			Thread {
				try {
					// Signals the waiter is about to call awaitIfPaused().
					// Combined with isPaused=true being set first, this is a
					// tight-enough handshake to avoid Thread.sleep-based timing.
					reachedWait.countDown()
					runBlocking { runner.awaitIfPaused() }
					resumed.countDown()
				} catch (_: InterruptedException) {
					// ignored
				}
			}
		waiter.isDaemon = true
		waiter.start()

		// Ensure the waiter thread reached the handshake.
		assertThat(reachedWait.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
		// resumed must still be blocked while paused.
		assertThat(resumed.count).isEqualTo(1L)

		runner.isPaused = false
		assertThat(resumed.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
		waiter.join(HANG_GUARD_MILLIS)
		assertThat(waiter.isAlive).isFalse()
	}

	@Test
	@DisplayName("awaitIfPaused is a no-op when not paused")
	fun awaitIfPausedNoop() {
		// A paced wait reads the clock first; an untimed wait would end by the default timeout of a test method.
		var clockReads = 0
		runner.nanoTime = {
			clockReads++
			0L
		}
		runBlocking { runner.awaitIfPaused() }
		assertThat(clockReads).isEqualTo(0)
	}

	@Test
	@DisplayName("throttle with non-positive delta is a no-op")
	fun throttleNonPositive() {
		assertNonPositiveThrottleReturnsEarly()
	}

	@Test
	@DisplayName("throttle with non-positive delta is a no-op even when paused")
	fun throttleNonPositiveWhenPaused() {
		// P1 fix: non-positive delta must early-return BEFORE awaitIfPaused().
		runner.isPaused = true
		assertNonPositiveThrottleReturnsEarly()
	}

	/** [SimulationRunner.throttle] reads the run's time before every wait, so no read means that it did not wait. */
	private fun assertNonPositiveThrottleReturnsEarly() {
		var timeReads = 0
		runner.authoritativeSimTime = {
			timeReads++
			null
		}
		runner.throttle(0.0)
		runner.throttle(-1.0)
		assertThat(timeReads).isEqualTo(0)
	}

	@Test
	@DisplayName("throttle sleeps roughly simDelta / speed seconds")
	fun throttleSleeps() {
		runner.speedMultiplier = 10.0 // 100ms for 1.0s delta
		val startNs = System.nanoTime()
		runner.throttle(1.0)
		val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
		// Must have slept at least ~80ms. Upper bound kept loose (<2000ms)
		// to avoid flakes on busy CI while still catching pathological hangs.
		assertThat(elapsedMs >= 80).isTrue()
		assertThat(elapsedMs < 2000).isTrue()
	}

	@Test
	@DisplayName("pollStepEvent returns true once after requestStepEvent, false on next poll")
	fun pollStepEventBasic() {
		assertThat(runner.pollStepEvent()).isFalse()
		runner.requestStepEvent()
		assertThat(runner.pollStepEvent()).isTrue()
		assertThat(runner.pollStepEvent()).isFalse()
	}

	@Test
	@DisplayName("pollStepTime returns the requested delta once, then null")
	fun pollStepTimeBasic() {
		assertThat(runner.pollStepTime()).isNull()
		runner.requestStepTime(2.5)
		assertThat(runner.pollStepTime()).isEqualTo(2.5)
		assertThat(runner.pollStepTime()).isNull()
	}

	@Test
	@DisplayName("requestStepTime validates dt is within 0.001..60.0")
	fun requestStepTimeValidation() {
		assertThrows(IllegalArgumentException::class.java) {
			runner.requestStepTime(0.0)
		}
		assertThrows(IllegalArgumentException::class.java) {
			runner.requestStepTime(-1.5)
		}
		assertThrows(IllegalArgumentException::class.java) {
			runner.requestStepTime(0.0009)
		}
		assertThrows(IllegalArgumentException::class.java) {
			runner.requestStepTime(60.1)
		}
		runner.requestStepTime(0.001) // inclusive lower bound
		assertThat(runner.pollStepTime()).isEqualTo(0.001)
		runner.requestStepTime(60.0) // inclusive upper bound
		assertThat(runner.pollStepTime()).isEqualTo(60.0)
	}

	@Test
	@DisplayName("event-step cancels a pending time-step and vice versa")
	fun mutualCancellation() {
		runner.requestStepTime(2.0)
		runner.requestStepEvent()
		assertThat(runner.pollStepTime()).isNull()
		assertThat(runner.pollStepEvent()).isTrue()

		runner.requestStepEvent()
		runner.requestStepTime(3.0)
		assertThat(runner.pollStepEvent()).isFalse()
		assertThat(runner.pollStepTime()).isEqualTo(3.0)
	}

	@Test
	@DisplayName("lost-wakeup regression: requestStepEvent concurrent with awaitIfPaused always wakes the waiter")
	fun lostWakeupRegression() {
		// Regression test for the lost-wakeup bug where stepEventRequested was written
		// under stepLock but read in the awaitIfPaused wait-condition under pauseLock.
		// With the single-lock fix, the notification can never arrive before wait().
		val iterations = 1_000
		repeat(iterations) {
			val fresh = SimulationRunner(context)
			fresh.isPaused = true

			val waiterReady = CountDownLatch(1)
			val waiterDone = CountDownLatch(1)

			val waiter =
				Thread {
					// Signal before calling awaitIfPaused to tighten the race window.
					waiterReady.countDown()
					runBlocking { fresh.awaitIfPaused() }
					waiterDone.countDown()
				}
			waiter.isDaemon = true
			waiter.start()

			waiterReady.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)
			// Request step immediately — races with awaitIfPaused entering wait().
			fresh.requestStepEvent()

			assertThat(waiterDone.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
			waiter.join(HANG_GUARD_MILLIS)
			assertThat(waiter.isAlive).isFalse()
		}
	}

	@Test
	@DisplayName("TOCTOU regression: awaitIfPaused consumes step-event atomically so pollStepEvent sees nothing left")
	fun toctouStepEventConsumedAtomically() {
		// Regression test: previously awaitIfPaused read stepEventRequested outside the lock
		// after releasing pauseLock, creating a window where pollStepEvent() could double-fire
		// the "consumed" property-change event. With the single-lock fix, awaitIfPaused consumes
		// the event atomically under the lock — pollStepEvent() always finds the flag already clear.
		val iterations = 10_000
		repeat(iterations) {
			val fresh = SimulationRunner(context)
			fresh.isPaused = true
			fresh.requestStepEvent()

			val falseEvents = mutableListOf<Boolean>()
			fresh.addPropertyChangeListener(SimulationRunner.PROP_STEP_EVENT_REQUESTED) { evt ->
				if (evt.newValue == false) falseEvents.add(false)
			}

			// awaitIfPaused must consume the event and return (not block: step event is pending).
			val done = CountDownLatch(1)
			val waiter =
				Thread {
					runBlocking { fresh.awaitIfPaused() }
					done.countDown()
				}
			waiter.isDaemon = true
			waiter.start()
			assertThat(done.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()

			// pollStepEvent must find nothing left — the event was already consumed atomically.
			assertThat(fresh.pollStepEvent()).isFalse()

			// The "false" property-change (consumed) must have fired exactly once.
			assertThat(falseEvents.size).isEqualTo(1)
		}
	}

	@Test
	@DisplayName("concurrent requestStepEvent and pollStepEvent does not deadlock or crash")
	fun concurrentStepEventRaceFree() {
		val iterations = 100_000
		val startLatch = CountDownLatch(1)
		
		val producer =
			Thread {
				startLatch.await()
				for (i in 0 until iterations) {
					runner.requestStepEvent()
				}
			}
		
		val consumer =
			Thread {
				startLatch.await()
				while (producer.isAlive) {
					runner.pollStepEvent()
				}
				// Drain remaining
				while (runner.pollStepEvent()) { /* drain */ }
			}
		
		producer.start()
		consumer.start()
		startLatch.countDown()
		
		producer.join(HANG_GUARD_MILLIS)
		consumer.join(HANG_GUARD_MILLIS)
		
		assertThat(producer.isAlive).isFalse()
		assertThat(consumer.isAlive).isFalse()
		assertThat(runner.pollStepEvent()).isFalse()
	}

	// ── Paced simulation time for the GUI clock (Issue #1421) ─────────────────

	@Test
	@DisplayName("pacedSimulationTime moves through each paced gap and stops at its end")
	fun pacedSimulationTimeFollowsGaps() {
		var nowNanos = 0L
		var engineTime = 0.0
		runner.useMaxSpeedPacedClocks({ nowNanos }, { engineTime })
		assertThat(runner.pacedSimulationTime()).isEqualTo(0.0)

		// The first authoritative gap covers 40..42 s (engine at 42 s, delta 2)
		engineTime = 42.0
		runner.throttle(2.0)
		val gapNanos = pacedGapNanos(2.0)
		assertThat(runner.pacedSimulationTime()).isEqualTo(40.0)
		nowNanos += gapNanos / 2
		assertThat(runner.pacedSimulationTime()).isCloseTo(41.0, 1e-6)
		nowNanos += gapNanos * 10
		assertThat(runner.pacedSimulationTime()).isEqualTo(42.0)

		// The next gap is anchored at the engine clock, not at the last gap's end
		engineTime = 45.0
		runner.throttle(3.0)
		assertThat(runner.pacedSimulationTime()).isEqualTo(42.0)
		nowNanos += gapNanos * 10
		assertThat(runner.pacedSimulationTime()).isEqualTo(45.0)
	}

	@Test
	@DisplayName("throttle without an authoritative engine timestamp publishes no gap")
	fun throttleWithoutAuthoritativeTimePublishesNothing() {
		var nowNanos = 0L
		runner.useMaxSpeedPacedClocks({ nowNanos }, { null })

		// A test thread reads no engine timestamp (the production analog is the dispatcher
		// thread's residual wall budget, PR #1430 review): the clock must hold at zero.
		runner.throttle(2.0)
		val gapNanos = pacedGapNanos(2.0)
		nowNanos += gapNanos / 2
		assertThat(runner.pacedSimulationTime()).isEqualTo(0.0)
		nowNanos += gapNanos * 10
		assertThat(runner.pacedSimulationTime()).isEqualTo(0.0)
	}

	@Test
	@DisplayName("successive authoritative gaps re-anchor and never stack")
	fun successiveAuthoritativeGapsReanchor() {
		var nowNanos = 0L
		var engineTime = 8.1
		runner.useMaxSpeedPacedClocks({ nowNanos }, { engineTime })
		runner.throttle(0.1)
		val firstNanos = pacedGapNanos(0.1)
		nowNanos += firstNanos * 10
		assertThat(runner.pacedSimulationTime()).isEqualTo(8.1)

		// The engine is already at 8.3 while the caller's delta (a residual dispatcher budget)
		// is only 0.09: the gap must span 8.21..8.3, not stack 0.09 on the old end 8.1.
		engineTime = 8.3
		runner.throttle(0.09)
		assertThat(runner.pacedSimulationTime()).isEqualTo(8.21)
		nowNanos += firstNanos
		assertThat(runner.pacedSimulationTime()).isCloseTo(8.3, 1e-6)
	}

	@Test
	@DisplayName("an off-thread residual call cannot push the clock, mid-sleep or after it")
	fun offThreadThrottleCannotPushExistingGap() {
		var nowNanos = 0L
		var engineTime: Double? = 6.0
		runner.useMaxSpeedPacedClocks({ nowNanos }, { engineTime })
		runner.throttle(1.0)
		val gapNanos = pacedGapNanos(1.0)
		nowNanos += gapNanos * 10
		assertThat(runner.pacedSimulationTime()).isEqualTo(6.0)

		// The dispatcher sleeps a residual off the simulation thread: no gap is published, so
		// the shown time stays anchored at the authoritative 6 s - read mid-sleep and after
		// the whole suppressed sleep window.
		engineTime = null
		runner.throttle(4.0)
		val suppressedNanos = pacedGapNanos(4.0)
		nowNanos += suppressedNanos / 2
		assertThat(runner.pacedSimulationTime()).isEqualTo(6.0)
		nowNanos += suppressedNanos * 10
		assertThat(runner.pacedSimulationTime()).isEqualTo(6.0)
	}
}
