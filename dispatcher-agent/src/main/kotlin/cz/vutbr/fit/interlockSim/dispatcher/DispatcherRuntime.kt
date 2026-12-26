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

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.withRoutingThread
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.koin.core.scope.Scope
import java.awt.EventQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The lifecycle of one context's dispatcher thread (Issue #1585, Goal 9B SP6.2): the host starts it before the
 * simulation run and stops it in a `finally` around the run, never a kDisco process.
 *
 * kDisco 0.7.0 has no run-start callback, so the thread starts before `run()`. No cycle runs before the first
 * published observation: the driver cycle waits on the snapshot signal, which only the control step fires. The
 * thread's liveness is this runtime's own flag ([isActive]), not the loop's: the loop's flag is down until the
 * main process starts, so a thread started before `run()` would end at once.
 *
 * - **Start** ([start]) runs the installed driver action on a thread named [DRIVER_THREAD_NAME], inside
 *   `runBlocking` and inside the routing-thread bracket of the routed pipeline ([withRoutingThread]), if one is
 *   installed. The runtime is single-use, like a kDisco `Simulation`: a second start throws.
 * - **Stop** ([stop]): stop posting (the flag goes down), close the routing run's hand-off side
 *   ([RoutedPipeline.endRun]), then cancel the driver's coroutine, which interrupts an LLM call in flight. The
 *   routing thread is closed by the bracket when the driver thread unwinds. A stop that comes before [start] is
 *   not lost: the start then runs no thread. Idempotent and safe from any thread.
 * - **Run identity** (Issue #1585 PR 2, closing #1571): one context runs once, so the context is the run's
 *   identity. The stop ends the run of the context's hand-off ([RunHandOff]): the routed pipeline's (through
 *   [RoutedPipeline.endRun]) or the rule-based arm's direct one; a post after that is refused, counted and logged.
 * - **Failure bound** (Issue #1585 PR 2, closing #1574): the driver loop and the routing thread share one bound
 *   ([FAILURE_BOUND] failures in a row). The thread that reaches it only reports it ([reportFailureBound]); the
 *   simulation thread ends the run at its next control step ([endRunIfFailureBoundReached], through
 *   `endRunByWatchdog` with [WatchdogStopCause.DISPATCHER_FAILURE_BOUND]), never by a cross-thread stop. While the
 *   run is paused no control step runs, so the end waits for the resume.
 * - **Barrier** (the lock-stepped rule-based arm): the control step waits in [awaitControlStep]. Whenever the
 *   driver thread ends, or the runtime stops, the barrier opens for the rest of the run, so a dead driver never
 *   leaves the simulation thread waiting in it; a control step of a runtime that was never started fails at once
 *   instead of waiting for a thread that does not exist.
 *
 * Bound `scoped` per simulation context in `dispatcherAgentModule`, never `single` (#1317), with an `onClose` that
 * stops it as a backstop. The wiring layer creates it eagerly and publishes it; hosts read it with
 * [dispatcherRuntimeOrNull], never by a first `get` from another thread.
 *
 * @param threadFactory builds the driver thread from its name and body; a test injects its own executor. The
 *   default is a daemon thread.
 * @since Issue #1585 (Goal 9B SP6.2, PR 1)
 */
class DispatcherRuntime(
	private val threadFactory: (String, Runnable) -> Thread = ::daemonThread
) {
	private val lock = Any()
	private var driverAction: (suspend () -> Unit)? = null
	private var routed: RoutedPipeline? = null
	private var handOff: RunHandOff? = null
	private val failureBound = AtomicReference<Throwable?>(null)
	private val failureBoundEnded = AtomicBoolean(false)
	private var controlStepBarrier: Semaphore? = null

	@Volatile
	private var started = false
	private var stopped = false
	private var driverJob: Job? = null
	private val barrierOpened = AtomicBoolean(false)

	@Volatile
	private var active = false

	@Volatile
	private var driverThread: Thread? = null

	@Volatile
	private var joinTimeoutBacking: Double? = null

	/**
	 * The join bound in seconds when the last [join] timed out (Issue #1586), else `null`: the run JSON records it as
	 * `dispatcherJoinTimeoutSeconds`, a detail of the end cause that never replaces it. [start] clears it (#1673
	 * review).
	 */
	val joinTimeoutSeconds: Double? get() = joinTimeoutBacking

	/**
	 * The queue gauge of this context's run (Issue #1624): the wiring attaches the arm's queues, the control step
	 * samples it ([sampleQueues]), the dispatcher dock and the run JSON read its published figures.
	 */
	val queueGauge: DispatcherQueueGauge = DispatcherQueueGauge()

	/**
	 * The correlation-cycle clock of this context's run (Issue #1620): advanced before each LLM cycle, read by the
	 * context's correlation map, routing hand-off and rejection records. Bound `scoped` as [CorrelationCycleCounter].
	 */
	val correlationCycles: CorrelationCycleCounter = CorrelationCycleCounter()

	/** Whether the dispatcher thread should keep cycling: from [start] to [stop]. The driver loop polls it. */
	val isActive: Boolean get() = active

	/** Whether the driver loop or the routing thread reported the failure bound ([reportFailureBound]). */
	val failureBoundReached: Boolean get() = failureBound.get() != null

	/**
	 * Installs the dispatcher thread's work: [driverAction] (the driver loop), bracketed by a routing run of
	 * [routed] when given, and the lock-step [controlStepBarrier] the runtime opens when the thread ends. [routed]
	 * reports its routing thread's failure bound to this runtime. [handOff] is the rule-based arm's direct hand-off,
	 * whose run the stop ends (the routed pipeline ends its own hand-off's run).
	 *
	 * @throws IllegalStateException if work is installed already or the runtime was started.
	 */
	fun install(
		routed: RoutedPipeline? = null,
		controlStepBarrier: Semaphore? = null,
		handOff: RunHandOff? = null,
		driverAction: suspend () -> Unit
	) {
		synchronized(lock) {
			check(this.driverAction == null) { "A driver action is already installed in this dispatcher runtime" }
			check(!started) { "This dispatcher runtime was started before its driver action was installed" }
			routed?.installOnFailureBound(::reportFailureBound)
			this.routed = routed
			this.handOff = handOff
			this.controlStepBarrier = controlStepBarrier
			this.driverAction = driverAction
		}
	}

	/**
	 * Starts the dispatcher thread, if a driver action is installed and no [stop] came first.
	 *
	 * @throws IllegalStateException on a second start: one context runs once (owner ruling R43).
	 */
	fun start() {
		val action =
			synchronized(lock) {
				check(!started) { "This dispatcher runtime was started already: one simulation context runs once" }
				started = true
				joinTimeoutBacking = null // no time-out of an earlier run is reported by a later one (#1673 review)
				if (stopped) {
					openBarrier()
					return
				}
				val installed = driverAction ?: return
				active = true
				installed
			}
		val thread = threadFactory(DRIVER_THREAD_NAME, Runnable { runDriver(action) })
		driverThread = thread
		try {
			thread.start()
		} catch (
			@Suppress("TooGenericExceptionCaught") e: Throwable
		) {
			// The thread never reaches its first cycle (Issue #847 R4-2: never die silently). Fail safe like
			// `stop()` (the flags, the routing run's end) and like a driver that ended at once (the barrier opens
			// for good): no later control step waits forever, the run goes on without a dispatcher. `join` still
			// returns at once: the field above holds a thread that was never started.
			synchronized(lock) {
				stopped = true
				active = false
			}
			routed?.endRun()
			openBarrier()
			logger.error(e) { "The dispatcher thread could not start: the run goes on without a dispatcher" }
		}
	}

	/**
	 * Waits until the dispatcher thread has ended, at most [boundSeconds] (Issue #1586): every run end joins it after
	 * [stop], before the run JSON is written and before the context's Koin scope closes. Returns at once when no thread
	 * was started. A join that times out is logged at WARN and kept as [joinTimeoutSeconds]; the leaked thread can post
	 * nothing into a later run (the run identity of #1585). An interrupt of the joining thread (a late Stop during the
	 * run's teardown) does not end the wait early: the join goes on against its original deadline and sets the
	 * interrupt flag again before it returns (#1673 review).
	 *
	 * @return `true` when the thread has ended (or never ran), `false` on a time-out.
	 * @throws IllegalStateException on the EDT: a join there would freeze the GUI.
	 * @throws IllegalArgumentException for a negative or infinite [boundSeconds].
	 */
	fun join(boundSeconds: Double): Boolean {
		require(boundSeconds >= 0.0 && boundSeconds.isFinite()) { "The join bound must be >= 0 and finite: $boundSeconds" }
		check(!EventQueue.isDispatchThread()) { "The dispatcher thread is never joined on the EDT" }
		val thread = driverThread ?: return true
		if (thread === Thread.currentThread()) return true
		val boundNanos = (boundSeconds * NANOS_PER_SECOND).toLong().coerceAtLeast(MIN_JOIN_NANOS)
		val ended = joinUntil(thread, System.nanoTime() + boundNanos)
		if (ended) return true
		joinTimeoutBacking = boundSeconds
		logger.warn {
			"The dispatcher thread did not end within $boundSeconds s of its stop; the run is recorded with the " +
				"time-out and the thread is left behind"
		}
		return false
	}

	/** Joins [thread] until it ends or [deadlineNanos] passes, across interrupts; returns whether it ended. */
	private fun joinUntil(
		thread: Thread,
		deadlineNanos: Long
	): Boolean {
		var interrupted = false
		try {
			while (thread.isAlive) {
				val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
				if (remainingMillis <= 0L) break
				try {
					thread.join(remainingMillis)
				} catch (e: InterruptedException) {
					interrupted = true
				}
			}
		} finally {
			if (interrupted) Thread.currentThread().interrupt()
		}
		return !thread.isAlive
	}

	/**
	 * The lock-step wait of the control step (simulation thread, Issue #907): waits until the driver has posted
	 * this tick's cycle, or until the barrier opened for good because the driver thread ended or the runtime
	 * stopped. Without a barrier it returns at once.
	 *
	 * @throws IllegalStateException when a barrier is installed and the runtime was never started: no thread could
	 *   ever release it, so the wait would never end. A host must start the runtime before `run()`.
	 */
	fun awaitControlStep() {
		val barrier = controlStepBarrier ?: return
		check(started) {
			"The dispatcher runtime of this context was not started before run(): its lock-stepped control step " +
				"would wait forever. Run the context inside runWithDispatcher(scope.dispatcherRuntimeOrNull())."
		}
		barrier.acquireUninterruptibly()
	}

	/**
	 * Stops the dispatcher: the flag goes down, the routing run is closed for the drain, the driver's coroutine is
	 * cancelled and the control-step barrier opens. Does not wait for the thread to end.
	 */
	fun stop() {
		// routed and handOff are read under the lock install wrote them under (kotlin-tech-lead Phase 4 F2): a stop
		// from a thread with no other edge to the wiring still ends their runs.
		val (job, routedRun, handOffRun) =
			synchronized(lock) {
				stopped = true
				active = false
				Triple(driverJob, routed, handOff)
			}
		routedRun?.endRun()
		handOffRun?.endRun()
		job?.cancel()
		openBarrier()
	}

	/**
	 * Reports the dispatcher failure bound (Issue #1585, closing #1574), from the driver thread or the routing thread
	 * that reached it: only the first report is kept and logged. The run is ended by the simulation thread at its next
	 * control step ([endRunIfFailureBoundReached]).
	 */
	fun reportFailureBound(failure: Throwable) {
		if (!failureBound.compareAndSet(null, failure)) return
		logger.error(failure) {
			"The dispatcher failure bound was reached on ${Thread.currentThread().name}: the run is ended at its next " +
				"control step"
		}
	}

	/**
	 * Simulation thread, once per control step, after the lock-step barrier and the replay feeder (Issue #1624, ruling
	 * D6): runs the step's [drain] and samples the queues around it at the step's tick D into [queueGauge], the high
	 * hand-off before the drain and the low-level queue at the drain's own boundary (review thread 2). No lock, no
	 * wait.
	 */
	fun sampleQueues(
		tick: Long,
		drain: () -> Unit
	) = queueGauge.sample(tick, drain)

	/**
	 * Simulation thread, at the control step: ends the run through [SimulationEnvironment.endRunByWatchdog] with
	 * [WatchdogStopCause.DISPATCHER_FAILURE_BOUND] when the failure bound was reported (the first cause of a run
	 * wins there), once. Returns whether the bound was reported.
	 */
	fun endRunIfFailureBoundReached(env: SimulationEnvironment): Boolean {
		if (failureBound.get() == null) return false
		if (failureBoundEnded.compareAndSet(false, true)) env.endRunByWatchdog(WatchdogStopCause.DISPATCHER_FAILURE_BOUND)
		return true
	}

	private fun runDriver(action: suspend () -> Unit) {
		try {
			runBlocking {
				synchronized(lock) {
					if (stopped) return@runBlocking
					driverJob = coroutineContext.job
				}
				withRoutingThread(routed, action)()
			}
		} catch (e: CancellationException) {
			logger.debug { "Dispatcher thread cancelled by the stop of its run: ${e.message}" }
		} catch (
			@Suppress("TooGenericExceptionCaught") e: Throwable
		) {
			// The thread has no uncaught-exception handler (Issue #847 R4-2): never die silently. A failure outside a
			// cycle (the routing-thread bracket, before or after the cycle loop) reports the failure bound too, so the
			// run ends at its next control step instead of going on with no dispatcher (traffic-simulation-expert
			// Phase 4 F3; the first report wins, so a bound the loop reported stays).
			logger.error(e) { "The dispatcher thread ended with a failure: it reports the dispatcher failure bound" }
			reportFailureBound(e)
		} finally {
			openBarrier()
		}
	}

	private fun openBarrier() {
		val barrier = controlStepBarrier ?: return
		if (barrierOpened.compareAndSet(false, true)) barrier.release(BARRIER_OPEN_PERMITS)
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The name of the dispatcher thread. */
		const val DRIVER_THREAD_NAME = "dispatcher-agent-driver"

		/**
		 * The dispatcher failure bound (Issue #1585, closing #1574): failures in a row, on the driver thread (a cycle
		 * whose exception escaped it) or on the routing thread (a batch whose routing threw), that end the run. Kept
		 * at the driver loop's earlier bound (#847 R4-2): a transient fault is always survived, a structural one is
		 * reported within seconds. A silent LLM cycle is no failure.
		 */
		const val FAILURE_BOUND: Int = 10

		private const val NANOS_PER_SECOND = 1.0e9

		/** The shortest wait of a join: one millisecond, as `Thread.join` needs a positive wait. */
		private val MIN_JOIN_NANOS = TimeUnit.MILLISECONDS.toNanos(1L)

		/** Permits that keep the barrier open for the rest of a run: far more than a run has control steps. */
		private const val BARRIER_OPEN_PERMITS = Int.MAX_VALUE / 2

		private fun daemonThread(
			name: String,
			body: Runnable
		): Thread = Thread(body, name).apply { isDaemon = true }
	}
}

/**
 * Runs [run] with [runtime]'s dispatcher thread around it (Issue #1585): [DispatcherRuntime.start] before, and
 * [DispatcherRuntime.stop] then the bounded [DispatcherRuntime.join] (Issue #1586, at most [joinBoundSeconds],
 * by default [WatchdogSettings.joinBoundSeconds]) in a `finally` after, for every way the run ends. A `null`
 * runtime runs [run] alone.
 */
inline fun <T> runWithDispatcher(
	runtime: DispatcherRuntime?,
	joinBoundSeconds: Double = WatchdogSettings.joinBoundSeconds(),
	run: () -> T
): T {
	runtime?.start()
	try {
		return run()
	} finally {
		runtime?.stop()
		runtime?.join(joinBoundSeconds)
	}
}

/**
 * The [DispatcherRuntime] the wiring layer published in this simulation context, or `null` when the context runs
 * no dispatcher thread, the slots are not bound, or the scope is closed.
 */
fun Scope.dispatcherRuntimeOrNull(): DispatcherRuntime? = publishedOrNull<DispatcherRuntime>()
