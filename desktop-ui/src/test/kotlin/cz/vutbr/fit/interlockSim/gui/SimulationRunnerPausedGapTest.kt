/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isBetween
import assertk.assertions.isCloseTo
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A pause during a long paced gap (Issue #1618 review): at 0.1x a 2 s gap is 20 wall s, so the runner waits on its
 * pause condition, not in an uninterruptible sleep. The pause cuts the gap at once and is held in the pause check
 * that follows the throttle (as the run loop calls them), the paced clock holds while paused, and on the resume the
 * rest of the gap is waited from where the clock stood.
 *
 * Timing: the thread states decide; [GUARD_MS] bounds each wait as a deadlock guard only. The paced clock runs on a
 * fake [SimulationRunner.nanoTime], so no wall time is measured.
 */
@DisplayName("SimulationRunner: a pause during a long paced gap (Issue #1618)")
class SimulationRunnerPausedGapTest {
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `a pause in a long gap is observed at once and holds the paced clock until the resume`() {
		val runner = SimulationRunner(mockk(relaxed = true))
		val now = AtomicLong(0L)
		runner.nanoTime = { now.get() }
		runner.authoritativeSimTime = { GAP_END }
		val failure = AtomicReference<Throwable?>()
		val sim =
			Thread({
				try {
					// The run loop's order: the throttle, then the pause check (advanceControlledStep).
					runner.throttleAt(GAP_DELTA, SLOW_RATE)
					runBlocking { runner.awaitIfPaused() }
				} catch (_: InterruptedException) {
					// The test ends the 20 s gap by an interrupt, as a Stop does.
				} catch (t: Throwable) {
					failure.set(t)
				}
			}, "paced-gap")
		sim.isDaemon = true
		sim.start()

		awaitCondition("the gap is published") { runner.pacedSimulationTime() == GAP_END - GAP_DELTA }
		now.set(QUARTER_GAP_NANOS)
		assertThat(runner.pacedSimulationTime(), name = "a quarter into the gap").isCloseTo(8.5, EPS)

		runner.isPaused = true
		awaitCondition("the pause is observed in the gap") { sim.state == Thread.State.WAITING || !sim.isAlive }
		assertThat(sim.state, name = "the gap's thread waits on the pause").isEqualTo(Thread.State.WAITING)
		assertThat(sim.stackTrace.any { it.methodName == "awaitIfPaused" }, name = "held in the pause check").isTrue()
		now.set(3 * QUARTER_GAP_NANOS)
		assertThat(runner.pacedSimulationTime(), name = "the paced clock while paused").isCloseTo(8.5, EPS)

		runner.isPaused = false
		awaitCondition("the gap goes on") { sim.state == Thread.State.TIMED_WAITING || !sim.isAlive }
		assertThat(sim.isAlive, name = "the rest of the gap is still waited").isTrue()
		assertThat(runner.isPaused, name = "resumed").isFalse()
		now.set(5 * QUARTER_GAP_NANOS)
		assertThat(runner.pacedSimulationTime(), name = "the paced clock after the resume").isBetween(8.6, GAP_END)

		sim.interrupt()
		sim.join(GUARD_MS)
		assertThat(failure.get(), name = "failure on the gap's thread").isNull()
	}

	/** Polls [condition]; fails after [GUARD_MS], a deadlock guard that never decides a passing test. */
	private fun awaitCondition(
		what: String,
		condition: () -> Boolean
	) {
		val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(GUARD_MS)
		while (!condition()) {
			check(System.nanoTime() < deadline) { "Timed out waiting until $what" }
			Thread.sleep(POLL_MS)
		}
	}

	private companion object {
		const val GAP_END = 10.0
		const val GAP_DELTA = 2.0
		const val SLOW_RATE = 0.1

		/** A quarter of the 20 s gap (2 simulated s at 0.1x). */
		const val QUARTER_GAP_NANOS = 5_000_000_000L
		const val EPS = 1e-9
		const val GUARD_MS = 10_000L
		const val POLL_MS = 5L
	}
}
