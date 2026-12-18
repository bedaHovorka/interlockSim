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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [AgentDriverLoop] (Issue #847 round 4, finding R4-2).
 *
 * ## The defect this class exists to close
 *
 * The dispatcher-agent driver used to be a bare loop installed straight onto
 * `ShuntingLoop.agentDriverAction`:
 *
 * ```kotlin
 * loop.agentDriverAction = {
 *     while (loop.isSimActive()) { driver.runCycle() }
 * }
 * ```
 *
 * run by a `:core` daemon thread that was `Thread { runBlocking { action() } }` with **no**
 * uncaught-exception handler. Anything escaping `runCycle()` therefore killed the driver thread
 * silently while the simulation kept ticking to its requested end time — a run that produced no
 * further decisions but still exited 0 and still reported a full-length simulated horizon.
 *
 * That is the fingerprint of round 3's run 1: the last planner summary was logged at
 * `simTime=216.0s, totalCycles=10` and no later summary ever appeared, yet the run continued to
 * 600.9 s.
 *
 * These tests pin the three properties that make such a death impossible to miss: a failing cycle
 * is logged and counted rather than fatal, a persistently failing loop stops loudly instead of
 * spinning, and cancellation still propagates.
 */
@DisplayName("AgentDriverLoop — a failing cycle must never kill the driver silently")
class AgentDriverLoopTest {
	@Test
	@DisplayName("the consecutive-failure bound is reported once, with the last failure (#1585, closing #1574)")
	fun reportsTheFailureBoundOnce() {
		val reports = mutableListOf<Throwable>()
		var cycles = 0
		val loop =
			AgentDriverLoop(
				isActive = { true },
				runCycle = { throw IllegalStateException("cycle ${++cycles} failed") },
				onFailureBound = { reports += it }
			)

		runBlocking { loop.run() }

		assertThat(loop.stoppedByFailures, "stoppedByFailures").isTrue()
		assertThat(cycles, "cycles run").isEqualTo(DispatcherRuntime.FAILURE_BOUND)
		assertThat(reports.size, "bound reports").isEqualTo(1)
		assertThat(reports.single().message, "reported failure").isEqualTo("cycle ${DispatcherRuntime.FAILURE_BOUND} failed")
	}

	@Test
	@DisplayName("intermittent failures never report the failure bound (#1585)")
	fun intermittentFailuresNeverReportTheBound() {
		val reports = mutableListOf<Throwable>()
		var cycles = 0
		val loop =
			AgentDriverLoop(
				isActive = { cycles < 3 * DispatcherRuntime.FAILURE_BOUND },
				runCycle = {
					cycles++
					if (cycles % DispatcherRuntime.FAILURE_BOUND != 0) throw IllegalStateException("cycle $cycles")
					true
				},
				onFailureBound = { reports += it }
			)

		runBlocking { loop.run() }

		assertThat(loop.stoppedByFailures, "stoppedByFailures").isFalse()
		assertThat(reports.size, "bound reports").isEqualTo(0)
	}

	@Test
	@DisplayName("runs cycles until the loop is no longer active")
	fun runsUntilInactive() {
		var cycles = 0
		val loop =
			AgentDriverLoop(
				isActive = { cycles < 3 },
				runCycle = {
					cycles++
					true
				}
			)

		runBlocking { loop.run() }

		assertThat(cycles, "cycles run").isEqualTo(3)
		assertThat(loop.stoppedByFailures, "stoppedByFailures").isFalse()
		assertThat(loop.failureCount, "failureCount").isEqualTo(0)
	}

	/** Issue #1531: the run-start work (the model-profile read) completes before the first cycle. */
	@Test
	@DisplayName("beforeFirstCycle runs once, before the first cycle")
	fun beforeFirstCycleRunsBeforeTheFirstCycle() {
		val events = mutableListOf<String>()
		var cycles = 0
		val loop =
			AgentDriverLoop(
				isActive = { cycles < 2 },
				runCycle = {
					cycles++
					events += "cycle"
					true
				},
				beforeFirstCycle = { events += "before" }
			)

		runBlocking { loop.run() }

		assertThat(events).isEqualTo(listOf("before", "cycle", "cycle"))
	}

	/** Issue #1531: a run stopped before its first cycle still waits for the run-start work. */
	@Test
	@DisplayName("beforeFirstCycle runs even when the loop is inactive from the start")
	fun beforeFirstCycleRunsWhenInactive() {
		var before = 0
		val loop = AgentDriverLoop(isActive = { false }, runCycle = { true }, beforeFirstCycle = { before++ })

		runBlocking { loop.run() }

		assertThat(before, "beforeFirstCycle calls").isEqualTo(1)
		assertThat(loop.cycleCount, "cycles").isEqualTo(0L)
	}

	/**
	 * Issue #1531 review: the driver waits for the model-profile read with the suspending
	 * [ModelProfileHolder.await], so cancelling the driver ends the wait at once instead of after
	 * the read's bound.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("a driver cancelled while it waits for the model-profile read stops waiting quickly")
	fun cancelledDriverStopsWaitingForTheRead() {
		val release = CountDownLatch(1)
		val entered = CountDownLatch(1)
		val holder = ModelProfileHolder()
		holder.start("qwen2.5:7b-instruct") { tag ->
			entered.countDown()
			// Bounded so a failed assert cannot leave the daemon reader spinning behind the latch.
			release.await(5_000L, TimeUnit.MILLISECONDS)
			ModelProfileRecord(tag, modelfileSha256 = null, numPredict = null)
		}
		val loop = AgentDriverLoop(isActive = { true }, runCycle = { true }, beforeFirstCycle = holder::await)

		runBlocking {
			val driver = launch(Dispatchers.Default) { loop.run() }
			assertThat(entered.await(5, TimeUnit.SECONDS), "the read reached the source").isTrue()
			val cancelledAt = System.nanoTime()
			driver.cancelAndJoin()
			val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelledAt)
			assertThat(millis, "cancel-to-join in ms").isLessThan(1_000L)
		}
		assertThat(loop.cycleCount, "cycles").isEqualTo(0L)
		release.countDown()
	}

	@Test
	@DisplayName("a throwing cycle is counted and the loop continues")
	fun throwingCycleDoesNotEndTheLoop() {
		var cycles = 0
		val loop =
			AgentDriverLoop(
				isActive = { cycles < 3 },
				runCycle = {
					cycles++
					if (cycles == 1) error("boom") else true
				}
			)

		runBlocking { loop.run() }

		assertThat(cycles, "cycles attempted").isEqualTo(3)
		assertThat(loop.failureCount, "failureCount").isEqualTo(1)
		assertThat(loop.stoppedByFailures, "stoppedByFailures").isFalse()
		assertThat(loop.lastFailure, "lastFailure").isNotNull()
	}

	@Test
	@DisplayName("consecutive failures past the bound stop the loop instead of spinning forever")
	fun persistentFailuresStopTheLoop() {
		var cycles = 0
		val loop =
			AgentDriverLoop(
				isActive = { true },
				runCycle = {
					cycles++
					error("always fails")
				},
				maxConsecutiveFailures = 4
			)

		runBlocking { loop.run() }

		assertThat(cycles, "cycles attempted").isEqualTo(4)
		assertThat(loop.failureCount, "failureCount").isEqualTo(4)
		assertThat(loop.stoppedByFailures, "stoppedByFailures").isTrue()
	}

	@Test
	@DisplayName("a successful cycle resets the consecutive-failure count")
	fun successResetsTheConsecutiveCount() {
		var cycles = 0
		val loop =
			AgentDriverLoop(
				isActive = { cycles < 9 },
				// Fails on every third cycle: never three failures in a row, so the loop must
				// run to completion even though it accumulates more failures than the bound.
				runCycle = {
					cycles++
					if (cycles % 3 == 0) error("intermittent") else true
				},
				maxConsecutiveFailures = 2
			)

		runBlocking { loop.run() }

		assertThat(cycles, "cycles attempted").isEqualTo(9)
		assertThat(loop.failureCount, "failureCount").isEqualTo(3)
		assertThat(loop.stoppedByFailures, "stoppedByFailures").isFalse()
	}

	@Test
	@DisplayName("CancellationException propagates and is not counted as a cycle failure")
	fun cancellationPropagates() {
		val loop =
			AgentDriverLoop(
				isActive = { true },
				runCycle = { throw CancellationException("shutting down") }
			)

		val thrown = assertThrows<CancellationException> { runBlocking { loop.run() } }

		assertThat(thrown, "propagated exception").isInstanceOf(CancellationException::class)
		assertThat(loop.failureCount, "failureCount").isEqualTo(0)
	}

	@Test
	@DisplayName("cycle count reflects every attempt, so a silent death is visible in the summary")
	fun cycleCountIsObservable() {
		var remaining = 5
		val loop =
			AgentDriverLoop(
				isActive = { remaining > 0 },
				runCycle = {
					remaining--
					true
				}
			)

		runBlocking { loop.run() }

		assertThat(loop.cycleCount, "cycleCount").isEqualTo(5L)
		assertThat(loop.cycleCount, "cycleCount").isGreaterThanOrEqualTo(loop.failureCount.toLong())
	}
}
