/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import assertk.all
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.cause
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.prop
import cz.ksimulantenbande.kdisco.Continuous
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Variable
import cz.vutbr.fit.interlockSim.context.watchdog.EngineLivenessGuard
import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.context.watchdog.RunHeartbeat
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.RunEnded
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The engine-liveness trigger of the run watchdog ends a stuck in-process run by cancellation (Issue #1485,
 * trigger 1): the guard reads a fake clock and a manual ticker advances it, so the test does not wait for the
 * 120 s floor. `run()` returns, delivers the run end as an early stop and throws [EngineStalledException]; the
 * grace path (the minimal run JSON and the process exit) is not reached. `@Timeout(threadMode = SEPARATE_THREAD)`
 * is the outer net, so a failing test cannot hang the build.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class EngineStuckRunCancelledTest : KoinTestBase() {
	/** A fake clock that a manual ticker advances by [STEP_NANOS] per tick, once [advancing] says so. */
	private class FakeTime(
		private val advancing: () -> Boolean
	) {
		val nanos = AtomicLong(0L)
		val sinks: MutableList<EngineStallReport> = CopyOnWriteArrayList()
		val exits: MutableList<Int> = CopyOnWriteArrayList()

		fun harness(integrationRetryLimit: Int? = null): RunHarnessSettings =
			RunHarnessSettings(
				integrationRetryLimit = integrationRetryLimit,
				// The grace path is not under test here: a fake clock would race through any short grace period.
				watchdog = WatchdogSettings.DEFAULT.copy(graceSeconds = NO_GRACE_EXPIRY_SECONDS),
				clock = { nanos.get() },
				ticker = {
					delay(REAL_TICK_MILLIS)
					if (advancing()) nanos.addAndGet(STEP_NANOS)
				},
				engineStallSink = { sinks += it },
				exitAction = { exits += it }
			)
	}

	@Test
	fun `a process body stuck at a constant simulated time is cancelled and the run ends as engine stalled`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = ShuntingLoop(context, endTime = END_TIME)
		val stuck = FaultInjectionProcessFixture.stuckAt(STALL_AT)
		var activated = false
		loop.controlStepListener =
			ControlStepListener {
				if (!activated) {
					activated = true
					Process.activate(stuck)
				}
			}
		context.setMainProcess(loop)
		val time = FakeTime { stuck.stalled }
		context.runHarnessSettings = time.harness()
		val ended = mutableListOf<RunEnded>()
		context.onRunEnded { ended += it }

		assertFailure { context.run() }
			.isInstanceOf(EngineStalledException::class)
			.prop(WatchdogStopException::simTime)
			.isEqualTo(STALL_AT)

		assertThat(context.lastRunEndTime, name = "run end time").isEqualTo(STALL_AT)
		assertThat(ended.map { it.endTimeReached }, name = "run ends delivered").isEqualTo(listOf(false))
		assertThat(loop.isSimActive(), name = "sim-active flag the async driver polls").isFalse()
		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.classification).isEqualTo(RunEndClassification.TERMINATED_EARLY)
		assertThat(time.sinks, name = "minimal run JSON written").isEmpty()
		assertThat(time.exits, name = "exit seam called").isEmpty()
	}

	/** Activated by [MutatingMotion] on every derivative call, far in the future: a state mutation. */
	private class Pinger : Process() {
		override suspend fun actions() {
			// Never runs: the clock does not reach it.
		}
	}

	/**
	 * The kDisco F1 shape: every derivative call changes the event queue, so every integration step restarts
	 * and the clock never leaves `t = 0`.
	 */
	private class MutatingMotion(
		private val x: Variable
	) : Continuous() {
		override fun derivatives() {
			x.rate = 1.0
			Process.activate(Pinger(), delay = FAR_AWAY)
		}
	}

	/** Main process that starts [MutatingMotion] and then holds. */
	private class MutatingMain : LoopProcess() {
		private val x = Variable(0.0)

		override suspend fun startAction() {
			x.start()
			MutatingMotion(x).start()
		}

		override suspend fun iteration() {
			// Nothing to do: the motion keeps the kernel restarting.
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	fun `a run caught in the RESTART retry loop with no retry bound still ends, by cancellation`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		context.setMainProcess(MutatingMain())
		val time = FakeTime { true }
		// No effective retry bound: only the watchdog can end this run.
		context.runHarnessSettings = time.harness(integrationRetryLimit = Int.MAX_VALUE - 1)

		assertFailure { context.run() }
			.isInstanceOf(EngineStalledException::class)
			.prop(WatchdogStopException::simTime)
			.isEqualTo(0.0)

		assertThat(time.sinks, name = "minimal run JSON written").isEmpty()
		assertThat(time.exits, name = "exit seam called").isEmpty()
	}

	@Test
	fun `a context whose run ended normally runs again`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		context.setMainProcess(ShuntingLoop(context, endTime = SHORT_END_TIME))
		// Pending listeners are re-wired on each run.
		val ended = mutableListOf<RunEnded>()
		context.onRunEnded { ended += it }

		context.run()
		// Run 2 reuses a finished main process, so only "not refused, delivers a run end" is pinned.
		context.run()

		assertThat(ended.size, name = "run ends delivered").isEqualTo(2)
	}

	@Test
	fun `a cancelled kernel that fails instead of returning still ends the run as engine stalled`() {
		val time = FakeTime { true }
		val failure = IllegalStateException("kernel failure surfaced by the cancellation")

		assertFailure {
			EngineLivenessGuard.runGuarded(
				time.harness(),
				RunHeartbeat(STALL_AT),
				NoOpSimulationController,
				{ null }
			) {
				try {
					awaitCancellation()
				} catch (_: CancellationException) {
					throw failure
				}
			}
		}.isInstanceOf(EngineStalledException::class)
			.all {
				prop(WatchdogStopException::simTime).isEqualTo(STALL_AT)
				cause().isNotNull().isEqualTo(failure)
			}
	}

	/**
	 * A controller whose step wait from [BLOCK_AT_STEP] on outlives the run: on its cancellation it throws [failure]
	 * instead. The earlier steps let the main process start, so its liveness flag is up when the kernel fails.
	 */
	private class FailingOnCancelController(
		private val failure: Throwable
	) : SimulationController by NoOpSimulationController {
		private var steps = 0

		/** Whether the blocking wait was entered; the test's fake clock advances only from then on. */
		@Volatile
		var blocked = false

		override suspend fun awaitIfPaused() {
			if (++steps < BLOCK_AT_STEP) return
			blocked = true
			try {
				awaitCancellation()
			} catch (_: CancellationException) {
				throw failure
			}
		}
	}

	@Test
	fun `a run whose cancelled kernel fails still ends through the watchdog as an early engine stall`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = ShuntingLoop(context, endTime = END_TIME)
		context.setMainProcess(loop)
		val failure = IllegalStateException("kernel failure surfaced by the cancellation")
		val controller = FailingOnCancelController(failure)
		val time = FakeTime { controller.blocked }
		context.runHarnessSettings = time.harness()
		val ended = mutableListOf<RunEnded>()
		context.onRunEnded { ended += it }

		assertFailure { context.run(controller) }
			.isInstanceOf(EngineStalledException::class)
			.cause()
			.isNotNull()
			.isEqualTo(failure)

		// endRunByWatchdog ran: the run end is an early stop and the dispatcher-agent liveness flag is down.
		assertThat(ended.map { it.endTimeReached }, name = "run ends delivered").isEqualTo(listOf(false))
		assertThat(loop.isSimActive(), name = "sim-active flag the async driver polls").isFalse()
		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.classification).isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	private companion object {
		const val SHORT_END_TIME = 20L
		const val BLOCK_AT_STEP = 5
		const val END_TIME = 600L

		/** A control-step time: control steps fire every 2 simulated seconds from t = 0. */
		const val STALL_AT = 40.0
		const val FAR_AWAY = 1.0e9
		const val REAL_TICK_MILLIS = 1L
		const val STEP_NANOS = 10_000_000_000L
		const val NO_GRACE_EXPIRY_SECONDS = 1.0e9
	}
}
