/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import kotlinx.coroutines.delay
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The engine-liveness watchdog is off in a trial run (Issue #1828): each lock-stepped cycle blocks simulated time for
 * as long as the model thinks, so the watchdog's budget (120 s of wall time plus 0.05 s per simulated second) ended
 * the run of items 6 and 7 as `ENGINE_STALLED` after a few cycles of a slow model. The lock-step has its own bound.
 *
 * The run harness's clock and ticker are faked, so a model call "lasts" an hour in no wall time: the clock jumps when
 * the model is asked, and the model answers once the watchdog had [CHECKS] checks at the later time, or after
 * [NO_CHECKS_MILLIS] when nothing checks (the watchdog is off).
 */
@DisplayName("A V2 trial run outlives the engine watchdog's budget while the model thinks (Issue #1828)")
class V2TrialRunEngineWatchdogTest : DispatcherKoinTestBase() {
	private val now = AtomicLong()
	private val checksWhileThinking = CountDownLatch(CHECKS)

	private val harness =
		RunHarnessSettings(
			clock = now::get,
			ticker = {
				delay(1)
				if (now.get() > 0L) checksWhileThinking.countDown()
			}
		)

	@Test
	fun `a model call longer than the watchdog's budget does not end the run`() {
		lateinit var context: DefaultSimulationContext
		val slow =
			object : ModelBackend {
				override fun chat(turn: ChatTurn): String {
					now.set(TimeUnit.HOURS.toNanos(1))
					checksWhileThinking.await(NO_CHECKS_MILLIS, TimeUnit.MILLISECONDS)
					return CorpusScript.DONE_REPLY
				}
			}
		val run =
			V2TrialRun(HORIZON_SECONDS, slow, track = {
				context = it
				it.runHarnessSettings = harness
				it
			})

		val failure = run.use { it.start() }

		assertThat(failure, name = "the run's failure").isNull()
		val settings = context.runHarnessSettings
		assertThat(settings.watchdog.engineLiveness, name = "engine liveness").isFalse()
		assertThat(settings, name = "every other setting is kept")
			.isEqualTo(harness.copy(watchdog = harness.watchdog.copy(engineLiveness = false)))
	}

	private companion object {
		const val HORIZON_SECONDS = 4L
		const val CHECKS = 5
		const val NO_CHECKS_MILLIS = 300L
	}
}
