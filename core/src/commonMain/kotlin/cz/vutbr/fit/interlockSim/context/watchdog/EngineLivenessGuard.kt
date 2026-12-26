/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.watchdog

import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.math.roundToLong

private val logger = KotlinLogging.logger {}

/**
 * The thin thread shell around [EngineLivenessWatchdog] (Issue #1485, trigger 1; ruling R5): one per run, it
 * checks the run once per tick, off the simulation thread, and acts on the verdict.
 *
 * **The sequence of a stall: Cancel -> Wait (grace) -> Write JSON -> Exit.**
 * 1. **Cancel.** On [EngineLivenessWatchdog.Verdict.FIRED] it calls [cancelRun], which cancels the coroutine job
 *    that runs `Simulation.run`. A run body that suspends or checks for cancellation returns; `run()` then
 *    delivers its run end, and the owner writes the full run JSON through the normal path with the end cause
 *    `ENGINE_STALLED`.
 * 2. **Wait.** It gives the run [WatchdogSettings.graceSeconds] to return ([close]).
 * 3. **Write JSON.** If the run has not returned by then -- a body that spins without suspending, which neither
 *    kDisco's `stop()` nor cancellation interrupts -- it calls [engineStallSink], which writes the minimal run
 *    JSON. It is written only here, not at the fire: a run that returns within the grace period writes its full
 *    JSON, and writing early would leave two files for one run. A run that returns after the sink wrote keeps the
 *    minimal JSON (JVM: deduplicated per recorder; native: one claim per run).
 * 4. **Exit.** It then calls [exitAction] with [ENGINE_STALLED_EXIT_CODE]. Only a process owner installs one (JVM
 *    `Main`, `:fast-sim`); without it (GUI, in-process tests) the spinning thread is abandoned.
 *
 * Nothing else crosses threads: no `Simulation.stop()` (kDisco's `stopRequested` is not volatile), no
 * `SimulationContext.stop()`, no thread interrupt (its flag could leak into the caller thread on a race with a
 * normal return). The guard reads the wall clock only through its injected [clock], so tests drive it with fake
 * time and call [tick] by hand.
 *
 * @since Issue #1485 (Goal 9B SP5.12)
 */
class EngineLivenessGuard private constructor(
	private val settings: WatchdogSettings,
	private val heartbeat: RunHeartbeat,
	private val watchdog: EngineLivenessWatchdog,
	private val clock: () -> Long,
	private val cancelRun: () -> Unit,
	private val engineStallSink: (EngineStallReport) -> Unit,
	private val exitAction: ((Int) -> Unit)?
) {
	@kotlin.concurrent.Volatile
	private var closed: Boolean = false

	@kotlin.concurrent.Volatile
	private var job: Job? = null

	/** Whether the trigger fired in this run: `run()` then ends it as `ENGINE_STALLED`. */
	@kotlin.concurrent.Volatile
	var fired: Boolean = false
		private set

	/**
	 * One check, on the guard's own thread: asks the watchdog and acts on its verdict (cancel, or the minimal run
	 * JSON and the exit). Public for tests that drive the guard by hand.
	 */
	fun tick(): EngineLivenessWatchdog.Verdict {
		if (closed) watchdog.markReturned()
		val verdict = watchdog.check(clock())
		when (verdict) {
			EngineLivenessWatchdog.Verdict.FIRED -> {
				fired = true
				logger.error {
					"The run watchdog found simulated time stopped at t=${heartbeat.simTime}; cancelling the run"
				}
				cancelRun()
			}

			EngineLivenessWatchdog.Verdict.GRACE_EXPIRED -> {
				// The run may have returned since the check: then neither the minimal JSON nor the exit.
				if (closed) return verdict
				val report = EngineStallReport(heartbeat.simTime)
				logger.error {
					"The cancelled run did not return within ${settings.graceSeconds} s; writing the run record " +
						"and ending the process with code $ENGINE_STALLED_EXIT_CODE"
				}
				// A sink that fails must not keep the process from ending, nor escape on the guard's coroutine.
				runCatching { engineStallSink(report) }
					.onFailure { logger.error(it) { "The minimal run record of the stalled run was not written" } }
				if (!closed) exitAction?.invoke(ENGINE_STALLED_EXIT_CODE)
			}

			EngineLivenessWatchdog.Verdict.RUNNING -> {
				// A running engine needs no action.
			}
		}
		return verdict
	}

	/**
	 * Start checking on a background coroutine, once per [ticker] call (default: a delay of
	 * [WatchdogSettings.checkIntervalSeconds]), until [close] or the grace expiry. It runs on
	 * [Dispatchers.Default], not on a thread of its own, so a run leaves no thread behind (a native
	 * single-thread dispatcher per run would never be closed).
	 */
	fun startTicking(ticker: (suspend () -> Unit)? = null): EngineLivenessGuard {
		if (!settings.engineLiveness) return this
		val interval = ticker ?: defaultTicker(settings)
		job =
			CoroutineScope(Dispatchers.Default).launch {
				while (!closed) {
					interval()
					if (closed || tick() == EngineLivenessWatchdog.Verdict.GRACE_EXPIRED) break
				}
			}
		return this
	}

	/** The run returned: stop checking. Never calls the sink or the exit action afterwards. */
	fun close() {
		closed = true
		job?.cancel()
	}

	companion object {
		private const val MILLIS_PER_SECOND: Double = 1000.0

		private fun defaultTicker(settings: WatchdogSettings): suspend () -> Unit {
			val millis = (settings.checkIntervalSeconds * MILLIS_PER_SECOND).roundToLong()
			return { delay(millis) }
		}

		/**
		 * A guard for one run, not yet ticking (see [startTicking]).
		 *
		 * @param harness The run owner's decisions: the trigger's settings ([RunHarnessSettings.watchdog]), the wall
		 *   clock in nanoseconds (read once here for the start of the run), the minimal run JSON sink and the exit
		 *   action (`null` abandons the spinning thread instead).
		 * @param heartbeat The simulated time the run publishes.
		 * @param pace Wall seconds per simulated second the run is allowed at this moment.
		 * @param exempt Whether the run is exempt from the wall clock at this moment.
		 * @param cancelRun Cancels the job that runs `Simulation.run`.
		 */
		fun create(
			harness: RunHarnessSettings,
			heartbeat: RunHeartbeat,
			pace: () -> Double,
			exempt: () -> Boolean,
			cancelRun: () -> Unit
		): EngineLivenessGuard =
			EngineLivenessGuard(
				settings = harness.watchdog,
				heartbeat = heartbeat,
				watchdog = EngineLivenessWatchdog(harness.watchdog, heartbeat, pace, exempt, harness.clock()),
				clock = harness.clock,
				cancelRun = cancelRun,
				engineStallSink = harness.engineStallSink,
				exitAction = harness.exitAction
			)

		/**
		 * The guard of one run of [mainProcess] under [controller], already ticking unless the trigger is off
		 * (Issue #1485, ruling R5). Its pace is the larger of the controller's
		 * ([SimulationController.watchdogPace]) and the main process's own real-time pace ([realTimePaceOf]); its
		 * exemption is [SimulationController.isWallClockExempt].
		 */
		fun startForRun(
			harness: RunHarnessSettings,
			heartbeat: RunHeartbeat,
			controller: SimulationController,
			mainProcess: () -> LoopProcess?,
			cancelRun: () -> Unit
		): EngineLivenessGuard =
			create(
				harness = harness,
				heartbeat = heartbeat,
				pace = { maxOf(controller.watchdogPace(), realTimePaceOf(mainProcess())) },
				exempt = controller::isWallClockExempt,
				cancelRun = cancelRun
			).startTicking(harness.ticker)

		/**
		 * Runs [kernel] (`Simulation.run`) under a guard of its own and returns whether the guard fired
		 * (Issue #1485, ruling R5). [kernel] runs in a child job of `runBlocking`, on the calling thread, so the
		 * kDisco engine rule "run on the caller thread" holds and the guard can cancel that job from its own
		 * thread. A failure of [kernel] still rethrows from here; a cancelled [kernel] returns normally. The guard is
		 * closed when [kernel] returns, however it returns.
		 *
		 * When the guard fired and the cancelled [kernel] surfaces a failure other than its cancellation, the run is
		 * still an engine stall: [EngineStalledException] at the last published simulated time, with that failure as
		 * its cause, so `ENGINE_STALLED` is not lost.
		 */
		fun runGuarded(
			harness: RunHarnessSettings,
			heartbeat: RunHeartbeat,
			controller: SimulationController,
			mainProcess: () -> LoopProcess?,
			kernel: suspend () -> Unit
		): Boolean {
			var guard: EngineLivenessGuard? = null
			return try {
				runBlocking {
					val runJob = launch { kernel() }
					val started = startForRun(harness, heartbeat, controller, mainProcess) { runJob.cancel() }
					guard = started
					try {
						runJob.join()
					} finally {
						started.close()
					}
					started.fired
				}
			} catch (e: CancellationException) {
				throw e
			} catch (
				@Suppress("TooGenericExceptionCaught") e: Exception
			) {
				if (guard?.fired == true) throw EngineStalledException(heartbeat.simTime, e)
				throw e
			}
		}

		/**
		 * The real-time pace of [main]: a [ShuntingLoop] or [MultiTrainLoop] with real-time sync sleeps
		 * `1 / speedMultiplier` wall seconds per simulated second inside its own body; any other main process, `0.0`.
		 *
		 * Read on the guard's thread: `speedMultiplier` and `enableRealTimeSync` are not volatile, so a change made
		 * on another thread may be seen one check late. That is benign: the budget only grows by the pace of the
		 * simulated time advanced at each check.
		 */
		fun realTimePaceOf(main: LoopProcess?): Double =
			when {
				main is ShuntingLoop && main.enableRealTimeSync -> 1.0 / main.speedMultiplier
				main is MultiTrainLoop && main.enableRealTimeSync -> 1.0 / main.speedMultiplier
				else -> 0.0
			}
	}
}
