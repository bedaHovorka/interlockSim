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
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherPacing
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A GUI run whose context publishes a [DispatcherPacing] (Issue #1618) runs its simulation thread on the pacing
 * controller: the paced rate is applied through the runner's throttle, the user's speed stays stored and is the upper
 * bound, and the run stays on one thread across a pause and a resume (engine rule (c), ADR part 1 §4).
 *
 * Timing: the conditions decide, wall time does not. [GUARD_SECONDS] is a deadlock guard only; the pause is held
 * until the test has seen it, and the run is short (60 simulated s at the paced 20x, then at the user's 10x).
 */
@Tag("integration-test")
@DisplayName("A GUI run of a paced context (Issue #1618)")
@Timeout(value = PacedGuiRunTest.GUARD_SECONDS, unit = TimeUnit.SECONDS)
class PacedGuiRunTest : KoinTestBase() {
	internal companion object {
		const val GUARD_SECONDS = 60L
		private const val END_TIME = 60L

		/** p95 = 0.15 s gives (2 − 0.5) × 2 / 0.15 = 20x. */
		private const val FAST_P95 = 0.15
		private const val USER_SPEED = 50.0
	}

	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `the run is paced on one thread across a pause and resume and the user's speed stays`() {
		val factory = get<SimulationContextFactory>()
		val ctx = TestFixtures.loadShuntingXml().use { factory.createContext(it) as DefaultSimulationContext }
		ctx.use { context ->
			context.getInOuts()
			context.setMainProcess(ShuntingLoop(context, endTime = END_TIME, enableRealTimeSync = false))
			val readers = Collections.synchronizedList(mutableListOf<Thread>())
			val pacing =
				DispatcherPacing(
					p95Seconds = {
						readers += Thread.currentThread()
						FAST_P95
					},
					minimumSpeed = 0.1
				)
			context.scope.publish(pacing)

			val completion = CountDownLatch(1)
			val controller = SimulationController(onCompleted = { completion.countDown() })
			controller.setSpeed(USER_SPEED)
			controller.start(context)
			val runner = requireNotNull(controller.runner)

			// Pause once the simulation thread has recomputed the rate, so the pause comes between two recomputes.
			waitUntil { runner.activePacing != null && readers.isNotEmpty() }
			val simThread = readers.first()
			runner.isPaused = true
			// The pause is acknowledged: the simulation thread really waits on the pause before the next event, not
			// merely in a throttle wait that a resume would overtake.
			waitUntil { isSuspendedInPause(simThread) || !runner.isRunning() }
			assertThat(isSuspendedInPause(simThread), name = "the simulation thread waits on the pause").isTrue()
			val readsBeforeResume = readers.size
			// The user changes the speed while the pacing is active: the effective rate is the smaller of both values.
			runner.speedMultiplier = 10.0
			assertThat(runner.activePacing?.currentSpeedMultiplier(), name = "the user's speed").isEqualTo(10.0)
			assertThat(runner.activePacing?.pacing?.pacedRate, name = "the paced rate").isNotNull()
			assertThat(readers.size, name = "recomputes while paused").isEqualTo(readsBeforeResume)
			runner.isPaused = false

			assertThat(completion.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "run completed").isTrue()
			assertThat(readers.size, name = "recomputes after the resume").isGreaterThan(readsBeforeResume)
			// Engine rule (c): the thread that paused is the thread that recomputes after the resume.
			assertThat(
				readers.toList().drop(readsBeforeResume).all { it === simThread },
				name = "every recompute after the resume is on the paused simulation thread"
			).isTrue()
			val threads = readers.toList().distinct()
			assertThat(threads.size, name = "threads that recomputed the rate").isEqualTo(1)
			assertThat(threads.single().name, name = "the recomputing thread").startsWith("SimulationRunner-sim")
			assertThat(runner.speedMultiplier, name = "stored user speed after the run").isEqualTo(10.0)
			assertThat(runner.activePacing, name = "pacing after the run").isNull()
			val figures = pacing.figures()
			assertThat(figures.pacingRateDistribution.values.sum(), name = "paced control steps").isGreaterThan(0L)
			assertThat(figures.pacingRateDistribution.keys.all { it.toDouble() <= USER_SPEED }).isTrue()
		}
	}

	/**
	 * Whether [thread] is suspended in the runner's pause wait: an untimed wait ([Thread.State.WAITING]) in the pause
	 * check before an event ([SimulationRunner.awaitIfPaused]). A throttle's timed wait is
	 * [Thread.State.TIMED_WAITING].
	 */
	private fun isSuspendedInPause(thread: Thread): Boolean =
		thread.state == Thread.State.WAITING &&
			thread.stackTrace.any { it.className == SimulationRunner::class.java.name && it.methodName == PAUSE_WAIT }

	/** Polls [condition] until it holds; the class `@Timeout` is the deadlock guard. */
	private fun waitUntil(condition: () -> Boolean) {
		while (!condition()) Thread.sleep(POLL_MS)
	}
}

private const val POLL_MS = 10L

/** The [SimulationRunner] method that holds a pause. */
private const val PAUSE_WAIT = "awaitIfPaused"
