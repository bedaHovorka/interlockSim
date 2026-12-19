/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.RunFatalCapture
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.FirstRunEnd
import cz.vutbr.fit.interlockSim.context.HostRunEnd
import cz.vutbr.fit.interlockSim.context.RateThrottle
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherPacing
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.SemiAutoApprovalGateway
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.util.currentSimulationTimeOrNull
import io.github.oshai.kotlinlogging.KotlinLogging
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Wall-clock throttling wrapper and [SimulationController] implementation.
 *
 * Implements Goal 8 pause/step/speed control on top of [SimulationContext.run].
 * Speed only affects the rate at which simulation events are observed in
 * wall-clock time; the event sequence, timestamps, and physics remain
 * identical to an unthrottled run.
 *
 * Threading model:
 *  - [start] launches a dedicated simulation thread that invokes [context.run].
 *  - The kDisco dispatcher is single-threaded; Swing/EDT may read/write
 *    [speedMultiplier] and [isPaused] concurrently with the simulation thread.
 *    [speedMultiplier] is `@Volatile`; [isPaused] and step-request flags are
 *    guarded by [lock].
 *  - [throttle] and [awaitIfPaused] are called from the simulation thread, via the
 *    [SimulationContext.run] `beforeEvent` hook, and from a dispatcher driver's own thread
 *    ([cz.vutbr.fit.interlockSim.dispatcher.DispatchTickLoop] paces the wall budget it has left; the
 *    [cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver] applies no rate since Issue #1618; see the core
 *    `SimulationController` threading contract). Only a caller that has an
 *    authoritative engine timestamp on its own thread publishes a paced gap (issue #1421, PR
 *    #1430 review).
 *  - An LLM run (Issue #1618) runs the simulation thread on a [PacingSimulationController] around this runner when
 *    its context publishes a [DispatcherPacing]: the run is throttled through [throttleAt] at the paced rate, and
 *    [speedMultiplier], the user's speed, is never written by it. The pacing controller is [activePacing] for the
 *    run's duration and is cleared in a `finally`.
 */
class SimulationRunner(
	private val context: SimulationContext
) : SimulationController,
	RateThrottle {
	private val pcs = PropertyChangeSupport(this)
	private val lifecycleLock = Any()

	/** Expose the context for dispatcher integration (SP2b.6, Issue #561) */
	val simulationContext: SimulationContext get() = context

	/** Single lock guarding pausedBacking, stepEventRequested, and stepTimeRequested. */
	private val lock = ReentrantLock()

	/** Signalled when the runner is unpaused or a step is requested. */
	private val unpaused = lock.newCondition()

	private var stepEventRequested: Boolean = false

	private var stepTimeRequested: Double? = null

	@Volatile
	private var stepTimeDeltaBacking: Double = DEFAULT_STEP_TIME_DELTA

	/**
	 * Time delta used by [requestStepTime] when advancing the simulation by a
	 * fixed amount of simulation time.
	 *
	 * Valid range: [MIN_STEP_TIME_DELTA]..[MAX_STEP_TIME_DELTA]. Values outside
	 * the range throw [IllegalArgumentException].
	 */
	var stepTimeDelta: Double
		get() = stepTimeDeltaBacking
		set(value) {
			require(value in MIN_STEP_TIME_DELTA..MAX_STEP_TIME_DELTA) {
				"stepTimeDelta must be in [$MIN_STEP_TIME_DELTA..$MAX_STEP_TIME_DELTA], got: $value"
			}
			stepTimeDeltaBacking = value
		}

	@Volatile
	private var simThread: Thread? = null

	/**
	 * The one end cause of the latest run (Issue #1586, closing #1549): first writer wins. A fresh value per [start],
	 * the context's own ([DefaultSimulationContext.prepareRunEnd]) when the context is one, so the context's writers
	 * (process failure, run watchdog, graceful stop, the return of `run()`) and this runner's (the user stop of
	 * [stop], how the simulation thread's `run()` returned, the abandon of [abandonStalledRun]) write into one value.
	 * Every writer writes before [isRunning] turns `false`, so a reader that saw it turn `false` sees the cause.
	 */
	@Volatile
	var runEnd: FirstRunEnd = FirstRunEnd()
		private set

	/**
	 * The failure that ended the latest run (Issue #1112): a view of [runEnd]. The process failure or kernel retry
	 * bound `context.run()` threw, itself or as suppressed by a run-end cancellation ([RunFailureEnd.failureOf]), a
	 * run-watchdog stop or the abandon of a spinning run; `null` for a user stop (written first, Issue #1586) and a
	 * run that ended without one.
	 */
	val lastFailure: SimulationException? get() = runEnd.value?.failure

	/**
	 * The last simulated time of this run when the engine-liveness watchdog abandoned its spinning thread
	 * (Issue #1485), else `null`; a stall whose run returned stays `null`. A view of [runEnd].
	 */
	val abandonedAt: Double? get() = runEnd.value?.abandonedAt

	/**
	 * The bound of the join of the dispatcher thread at the run's end (Issue #1586), in seconds; `null` (the default)
	 * takes the run watchdog's grace period ([WatchdogSettings.graceSeconds] of the run's settings). Set before
	 * [start]; a test sets a few milliseconds.
	 */
	@Volatile
	internal var joinBoundOverride: Double? = null

	/** The join bound of the current run (Issue #1586), resolved at [start]. */
	@Volatile
	var joinBoundSeconds: Double = WatchdogSettings.DEFAULT_GRACE_SECONDS
		private set

	/**
	 * The join bound when the join of the dispatcher thread at the latest run's end timed out (Issue #1586), else
	 * `null`: the run JSON records it as `dispatcherJoinTimeoutSeconds`.
	 */
	val dispatcherJoinTimeoutSeconds: Double? get() = dispatcherRuntime?.joinTimeoutSeconds

	/**
	 * One paced gap between two events: the run sleeps [sleepNanos] from [startNanos] while the
	 * simulated time moves from [baseTime] to `baseTime + delta` (Issue #1421).
	 */
	private data class PacedGap(
		val baseTime: Double,
		val delta: Double,
		val startNanos: Long,
		val sleepNanos: Long
	)

	/**
	 * The rest of a paced gap a pause cut (Issue #1618 review): the run's time [reached] when the pause came, the gap's
	 * [end] and the [restNanos] of wall time still to wait.
	 */
	private data class CutGap(
		val reached: Double,
		val end: Double,
		val restNanos: Long
	)

	/** The gap a pause cut, waited after the resume by [awaitIfPaused]; simulation thread, guarded by [lock]. */
	private var cutGap: CutGap? = null

	/** The latest paced gap; written by the simulation thread in [throttle], read by the GUI clock. */
	@Volatile
	private var pacedGap: PacedGap = PacedGap(0.0, 0.0, 0L, 0L)

	/** Wall clock for [pacedSimulationTime]; replaceable so tests control it. */
	internal var nanoTime: () -> Long = System::nanoTime

	/**
	 * The run's authoritative simulation time on the calling thread, or `null` when none exists
	 * (off the simulation thread, unit tests). Only a non-null reading publishes a paced gap, so
	 * the GUI clock can never invent time. Replaceable so tests control it (same seam as
	 * [nanoTime]); the production default comes from [currentSimulationTimeOrNull].
	 */
	internal var authoritativeSimTime: () -> Double? = { currentSimulationTimeOrNull() }

	@Volatile
	private var speedMultiplierBacking: Double = DEFAULT_SPEED

	private var pausedBacking: Boolean = false

	/**
	 * Wall-clock speed multiplier. 1.0 = real-time (simulation seconds
	 * elapse in wall-clock seconds); 2.0 = twice as fast; 0.5 = half speed.
	 *
	 * Valid range: [MIN_SPEED]..[MAX_SPEED]. Values outside the range
	 * throw [IllegalArgumentException].
	 *
	 * Fires a [PropertyChangeSupport] event with name [PROP_SPEED_MULTIPLIER]
	 * on change.
	 */
	var speedMultiplier: Double
		get() = speedMultiplierBacking
		set(value) {
			SimulationPacing.requireSpeedMultiplier(value)
			val old = speedMultiplierBacking
			if (old != value) {
				speedMultiplierBacking = value
				pcs.firePropertyChange(PROP_SPEED_MULTIPLIER, old, value)
			}
		}

	/**
	 * Pause flag. When true, [awaitIfPaused] blocks the simulation thread
	 * without advancing simulation time. When set back to false, any blocked
	 * thread is released.
	 *
	 * Fires a [PropertyChangeSupport] event with name [PROP_IS_PAUSED]
	 * on change.
	 */
	@get:JvmName("isPausedProp")
	var isPaused: Boolean
		get() = lock.withLock { pausedBacking }
		set(value) {
			val old: Boolean
			lock.withLock {
				old = pausedBacking
				if (old == value) return
				pausedBacking = value
				// Also on a pause: a paced gap waits on this condition and holds on a pause (Issue #1618).
				unpaused.signalAll()
			}
			pcs.firePropertyChange(PROP_IS_PAUSED, old, value)
		}

	fun requestStepEvent() {
		val oldEvent: Boolean
		val oldTime: Double?
		lock.withLock {
			oldEvent = stepEventRequested
			oldTime = stepTimeRequested
			stepEventRequested = true
			stepTimeRequested = null
			unpaused.signalAll()
		}
		if (!oldEvent) pcs.firePropertyChange(PROP_STEP_EVENT_REQUESTED, false, true)
		if (oldTime != null) pcs.firePropertyChange(PROP_STEP_TIME_REQUESTED, oldTime, null)
	}

	fun requestStepTime(simSeconds: Double) {
		require(simSeconds in MIN_STEP_TIME_DELTA..MAX_STEP_TIME_DELTA) {
			"Step-time delta must be in [$MIN_STEP_TIME_DELTA..$MAX_STEP_TIME_DELTA], got: $simSeconds"
		}
		val oldEvent: Boolean
		val oldTime: Double?
		lock.withLock {
			oldEvent = stepEventRequested
			oldTime = stepTimeRequested
			stepTimeRequested = simSeconds
			stepEventRequested = false
			unpaused.signalAll()
		}
		if (oldEvent) pcs.firePropertyChange(PROP_STEP_EVENT_REQUESTED, true, false)
		if (oldTime != simSeconds) pcs.firePropertyChange(PROP_STEP_TIME_REQUESTED, oldTime, simSeconds)
	}

	override fun pollStepEvent(): Boolean {
		val r: Boolean
		lock.withLock {
			r = stepEventRequested
			if (r) stepEventRequested = false
		}
		if (r) pcs.firePropertyChange(PROP_STEP_EVENT_REQUESTED, true, false)
		return r
	}

	override fun pollStepTime(): Double? {
		val r: Double?
		lock.withLock {
			r = stepTimeRequested
			if (r != null) stepTimeRequested = null
		}
		if (r != null) pcs.firePropertyChange(PROP_STEP_TIME_REQUESTED, r, null)
		return r
	}

	/**
	 * Request an immediate pause from the simulation thread (e.g., triggered by a collision warning).
	 *
	 * Thread-safe: may be called from the simulation thread; sets [isPaused] to `true` so that the
	 * next [awaitIfPaused] tick suspends the loop.
	 *
	 * @since Issue #611 (Goal 3 SP1)
	 */
	override fun requestPause() {
		isPaused = true
	}

	/**
	 * Release a previously requested pause, allowing the simulation to continue.
	 *
	 * Thread-safe: delegates to the [isPaused] setter, which signals all waiters under [lock].
	 * Calling this when not paused is a harmless no-op (the setter short-circuits when the value
	 * is already `false`).
	 *
	 * @since Issue #872 (SP2c.26 follow-up I1)
	 */
	override fun requestResume() {
		isPaused = false
	}

	override fun isPaused(): Boolean = lock.withLock { pausedBacking }

	/** Register a listener for all property change events. */
	fun addPropertyChangeListener(listener: PropertyChangeListener) {
		pcs.addPropertyChangeListener(listener)
	}

	/** Register a listener for a specific property. */
	fun addPropertyChangeListener(
		propertyName: String,
		listener: PropertyChangeListener
	) {
		pcs.addPropertyChangeListener(propertyName, listener)
	}

	fun removePropertyChangeListener(listener: PropertyChangeListener) {
		pcs.removePropertyChangeListener(listener)
	}

	fun removePropertyChangeListener(
		propertyName: String,
		listener: PropertyChangeListener
	) {
		pcs.removePropertyChangeListener(propertyName, listener)
	}

	/**
	 * Launch the simulation on a dedicated daemon thread. Idempotent: if a
	 * simulation thread is already live, this call is a no-op.
	 */
	fun start() {
		synchronized(lifecycleLock) {
			val existing = simThread
			if (existing != null && existing.isAlive) {
				logger.debug { "start() ignored — simulation thread already alive" }
				return
			}
			runEnd = (context as? DefaultSimulationContext)?.prepareRunEnd() ?: FirstRunEnd()
			armEngineWatchdog()
			// Issue #1625: the run's FATAL capture counts until the STOPPED handler writes the run JSON.
			RunFatalCapture.startIn(context.scope)
			// Resolved here on the EDT, bound on the simulation thread below (ruling D1 of #1625).
			val capture = RunFatalCapture.of(context.scope)
			dispatcherRuntime = dispatcherRuntimeOf(context)
			val end = runEnd
			val joinBound = joinBoundSeconds
			val thread =
				Thread(
					{
						// Issue #1625 (ruling D1): this thread and the dispatcher threads it starts are the run's threads for
						// the FATAL capture, also for the failure logged in runSimulationThread.
						RunFatalCapture.boundTo(capture) { runSimulationThread(end, joinBound) }
					},
					"SimulationRunner-sim"
				)
			thread.isDaemon = true
			simThread = thread
			thread.start()
		}
	}

	/**
	 * The body of the simulation thread [start] launches: the run with its dispatcher (Issue #1585, #1586), how it
	 * ended recorded into [end], and the shared exit point that clears the thread's liveness state.
	 */
	@Suppress("TooGenericExceptionCaught")
	private fun runSimulationThread(
		end: FirstRunEnd,
		joinBound: Double
	) {
		try {
			// Issue #1585: the dispatcher thread starts before the run and stops in the finally below;
			// Issue #1586: that finally also joins it, bounded, before this thread ends.
			runWithDispatcher(dispatcherRuntime, joinBound) { runRecordingItsEnd(end) }
		} catch (e: InterruptedException) {
			logger.debug { "Simulation thread interrupted: ${e.message}" }
			Thread.currentThread().interrupt()
		} catch (t: Throwable) {
			// Also a failure a run-end cancellation carries as suppressed (Issue #1324), as headless.
			// A cause written during the run (a user stop, a process failure) stays (Issue #1586).
			logger.error(t) { "Simulation thread terminated unexpectedly" }
		} finally {
			// Issue #1032 review follow-up (PR #1071): clear the dispatcher-agent
			// liveness flag from this shared exit point too. It runs for every way
			// the simulation thread can end — natural completion, an interrupt, or
			// an unrelated Throwable escaping context.run() without ever calling
			// stop()/errorStop() (e.g. a bug in a dispatcher component) — so it
			// covers exits that reach neither ShuntingLoop.interLoopSleep's
			// end-time branch nor DefaultSimulationContext.stop(). Safe casts make
			// this a no-op for non-ShuntingLoop runs; idempotent with the GUI's
			// own pre-interrupt clear in SimulationController.stop().
			val mainProcess = (context as? DefaultSimulationContext)?.mainProcess
			(mainProcess as? ShuntingLoop)?.signalStopped()
			synchronized(lifecycleLock) {
				if (simThread === Thread.currentThread()) {
					simThread = null
				}
			}
		}
	}

	/**
	 * Runs the context and records how its `run()` returned into [end] (Issue #1586), before the dispatcher join
	 * that follows: a Stop during the join finds the run's own cause. An interrupt is no failure.
	 */
	@Suppress("TooGenericExceptionCaught") // rethrown: only recorded here
	private fun runRecordingItsEnd(end: FirstRunEnd) {
		// Issue #1618: an LLM run's simulation thread runs on the pacing controller; restored in the finally below.
		val pacing = dispatcherPacingOf(context)?.let { PacingSimulationController(this, this, it) }
		activePacing = pacing
		try {
			context.run(controller = pacing ?: this)
		} catch (t: Throwable) {
			end.record(HostRunEnd.ended(if (t is InterruptedException) null else RunFailureEnd.failureOf(t)))
			throw t
		} finally {
			activePacing = null
		}
		end.record(HostRunEnd.ended(null))
	}

	/**
	 * The pacing controller of the running LLM run (Issue #1618), `null` before and after the run and for every other
	 * arm. Read by the status bar's pacing indicator; safe from any thread.
	 */
	@Volatile
	var activePacing: PacingSimulationController? = null
		private set

	/**
	 * The GUI variant of the run watchdog's engine-liveness trigger (Issue #1485, ruling R5 and R8): the
	 * [DispatcherRunConfig] settings, no exit action -- the editor is never killed -- and a sink that abandons a
	 * simulation thread that spins past the grace period ([abandonStalledRun]). Paused time and an open SEMI_AUTO
	 * modal do not count ([isWallClockExempt]).
	 */
	private fun armEngineWatchdog() {
		joinBoundSeconds = joinBoundOverride ?: WatchdogSettings.joinBoundSeconds()
		val harnessed = context as? DefaultSimulationContext ?: return
		// Optional bindings; a test double's scope may not be a real Koin registry (see SimulationController.start).
		approvalGateway = runCatching { harnessed.scope.getOrNull<SemiAutoApprovalGateway>() }.getOrNull()
		val config =
			runCatching { harnessed.scope.getOrNull<DispatcherRunConfig>() }.getOrNull()
				?: DispatcherRunConfig.fromProperties()
		val watchdog = config.watchdogSettings()
		joinBoundSeconds = joinBoundOverride ?: WatchdogSettings.joinBoundSeconds(watchdog.graceSeconds)
		harnessed.runHarnessSettings =
			harnessed.runHarnessSettings.copy(
				watchdog = watchdog,
				engineStallSink = ::abandonStalledRun,
				exitAction = null
			)
	}

	/**
	 * A cancelled run did not return within the grace period (Issue #1485): its simulation thread spins without
	 * suspending and nothing in the process can stop it. The runner records the run as failed with
	 * [EngineStalledException] and lets go of the thread, so [isRunning] turns `false` and the monitor reports the
	 * run finished. The daemon thread is abandoned, not killed; the editor stays usable.
	 */
	private fun abandonStalledRun(report: EngineStallReport) {
		// Flag first (Issue #1032 order): the abandoned thread never reaches its finally block and the natural STOPPED
		// path does not call SimulationController.stop(), so the sim-side liveness flag would stay up and a late
		// cycle would post its stale decision instead of discarding it (this flag is what the driver's post-plan
		// discard guard reads; the dispatcher thread is driven by the dispatcher runtime, Issue #1585, and is
		// stopped below). One @Volatile write, safe from this watchdog thread.
		((context as? DefaultSimulationContext)?.mainProcess as? ShuntingLoop)?.signalStopped()
		// The abandoned thread never reaches the finally that stops and joins the dispatcher runtime (Issues #1585,
		// #1586): this watchdog thread does both, the join bounded, before it lets go of the simulation thread.
		dispatcherRuntime?.let { runtime ->
			runtime.stop()
			runtime.join(joinBoundSeconds)
		}
		// Replaces the simulation thread's own cause; a user stop stays the cause and carries the time (#1586, #1673).
		runEnd.recordAbandon(EngineStalledException(report.simTime), report.simTime)
		logger.error { "Abandoning the simulation thread: simulated time stopped at t=${report.simTime}" }
		synchronized(lifecycleLock) { simThread = null }
	}

	/**
	 * The context's dispatcher runtime (Issue #1585), read at [start]; `null` for a run without a dispatcher thread.
	 * Stopped by [stop], by the simulation thread's finally and by [abandonStalledRun].
	 */
	@Volatile
	private var dispatcherRuntime: DispatcherRuntime? = null

	/** The run's SEMI_AUTO approval gateway, read by [isWallClockExempt] from the watchdog's thread. */
	@Volatile
	private var approvalGateway: SemiAutoApprovalGateway? = null

	/** Wall seconds per simulated second at the current speed: the watchdog's budget pace (Issue #1485). */
	override fun watchdogPace(): Double = 1.0 / speedMultiplierBacking

	/**
	 * Paused time and an open SEMI_AUTO approval modal, which blocks the simulation thread, do not count against the
	 * watchdog's budget (Issue #1485, ruling R6). #1440 removes the modal clause with the modal.
	 */
	override fun isWallClockExempt(): Boolean = isPaused() || approvalGateway?.isApprovalOpen() == true

	/**
	 * Request simulation shutdown. Records the user stop as the run's end cause first (Issue #1586: before the
	 * interrupt, so a failure the interrupt surfaces is never the first writer), then interrupts the simulation
	 * thread and wakes any paused wait. Returns at once: the simulation thread stops and joins the dispatcher
	 * thread in its own finally. Safe to call when not started. Idempotent.
	 */
	fun stop() {
		if (simThread != null) runEnd.record(HostRunEnd.USER_STOP)
		// Issue #1585: stop the dispatcher first (stop posting, close the routing run, cancel an LLM call in
		// flight); the simulation thread's own finally stops it again, idempotently.
		dispatcherRuntime?.stop()
		// Interrupt under lifecycleLock only; do NOT hold two locks at once.
		synchronized(lifecycleLock) {
			val thread = simThread
			if (thread != null && thread.isAlive) {
				thread.interrupt()
			}
		}
		// Wake any paused wait OUTSIDE lifecycleLock so we never hold both locks.
		lock.withLock { unpaused.signalAll() }
		// simThread is cleared by the simulation thread's own finally block
		// once it truly terminates.
	}

	/** True if a simulation thread has been started and is still alive. */
	fun isRunning(): Boolean = simThread?.isAlive == true

	/**
	 * Suspends the simulation coroutine while [isPaused] is true.
	 *
	 * Returns immediately when not paused. Also returns early if a step-event
	 * ([requestStepEvent]) or step-time request ([requestStepTime]) is pending —
	 * the step-event is consumed atomically under [lock]; the step-time value is
	 * left for the caller to read via [pollStepTime].
	 *
	 * Safe to block here: this is always invoked on the dedicated
	 * `SimulationRunner-sim` thread via a `runBlocking` dispatcher, so
	 * awaiting [unpaused] never pins a shared coroutine thread pool.
	 *
	 * All three mutable fields ([pausedBacking], [stepEventRequested],
	 * [stepTimeRequested]) are guarded by [lock]. Evaluating the wait condition
	 * and awaiting [unpaused] happen under the same lock, so signals from
	 * [requestStepEvent], [requestStepTime], or the [isPaused] setter can never
	 * be lost between the condition check and the await call.
	 */
	override suspend fun awaitIfPaused() {
		var consumedStep = false
		lock.withLock {
			if (!awaitPauseLiftedLocked()) return
			// Consume a pending step-event atomically while still holding the lock,
			// eliminating the TOCTOU window that existed when consumption was deferred
			// outside the synchronized block.
			if (stepEventRequested) {
				stepEventRequested = false
				consumedStep = true
			}
			waitCutGapLocked()
		}
		// Fire property-change event outside the lock — pcs callbacks must not
		// be invoked while holding any internal lock.
		if (consumedStep) pcs.firePropertyChange(PROP_STEP_EVENT_REQUESTED, true, false)
		// stepTimeRequested is intentionally left unconsumed; the beforeEvent
		// lambda reads it via pollStepTime() to compute the step-time window.
	}

	/**
	 * Waits while [pauseHolds]; `false` when interrupted (the interrupt flag is set again). Guarded by [lock].
	 */
	private fun awaitPauseLiftedLocked(): Boolean {
		while (pauseHolds()) {
			try {
				unpaused.await()
			} catch (e: InterruptedException) {
				Thread.currentThread().interrupt()
				return false
			}
		}
		return true
	}

	/**
	 * Waits the rest of a paced gap a pause cut ([cutGap], Issue #1618 review) after the pause is lifted: the paced
	 * clock goes on from the position it held. Guarded by [lock].
	 */
	private fun waitCutGapLocked() {
		val cut = cutGap ?: return
		cutGap = null
		pacedGap = PacedGap(cut.reached, cut.end - cut.reached, nanoTime(), cut.restNanos)
		try {
			awaitPacedGapLocked(cut.end, cut.restNanos, cutByPause = false)
		} catch (e: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	/**
	 * Sleep wall-clock time proportional to the simulation delta scaled by
	 * [speedMultiplier]. Called from the `beforeEvent` hook after [awaitIfPaused]
	 * has already handled any pause state for this cycle, and from the dispatcher
	 * drivers' own threads with the wall budget they have left.
	 *
	 * @param simDeltaSeconds Simulation time advanced since the previous
	 *     tick, in seconds. Zero or negative values are a no-op.
	 */
	@Throws(InterruptedException::class)
	override fun throttle(simDeltaSeconds: Double) {
		throttleAt(simDeltaSeconds, speedMultiplierBacking)
	}

	/**
	 * [throttle] at [rate] instead of the user's [speedMultiplier] (Issue #1618, [RateThrottle]): the pacing
	 * controller of an LLM run applies its rate here, so the paced gap the GUI clock follows stays exact.
	 */
	@Throws(InterruptedException::class)
	override fun throttleAt(
		simDeltaSeconds: Double,
		rate: Double
	) {
		RateThrottle.requireThrottleRate(rate)
		if (simDeltaSeconds <= 0.0) return
		val speed = rate
		val sleepMs = Math.round(simDeltaSeconds / speed * MILLIS_PER_SECOND)
		// Publish the gap before sleeping through it, so the GUI clock can follow it (Issue
		// #1421). Published only with an authoritative engine timestamp on the calling thread:
		// the gap ends at the run's current time there (the run loop advances the clock to the
		// next event before it throttles). The dispatcher drivers pace their residual wall
		// budget on their own thread, where that read fails -- their sleep is wall pacing, not
		// sim-time position, so they sleep without publishing and the GUI clock holds at the
		// last authoritative gap (PR #1430 review).
		val end = authoritativeSimTime()
		if (end == null) {
			if (sleepMs > 0) Thread.sleep(sleepMs)
			return
		}
		pacedGap =
			PacedGap(
				baseTime = end - simDeltaSeconds,
				delta = simDeltaSeconds,
				startNanos = nanoTime(),
				sleepNanos = (simDeltaSeconds / speed * NANOS_PER_SECOND).toLong()
			)
		lock.withLock {
			cutGap = null // a rest no pause check waited (a step-time window) is not carried into this gap
			if (sleepMs > 0) awaitPacedGapLocked(end, TimeUnit.MILLISECONDS.toNanos(sleepMs), cutByPause = true)
		}
	}

	/**
	 * Waits out the paced gap that ends at [end] simulated seconds, [gapNanos] wall nanoseconds, on [unpaused]
	 * (Issue #1618 review), so a pause cuts it at once. Guarded by [lock]. A pause that starts during the gap stops
	 * the paced clock at the position reached and leaves the rest to [awaitIfPaused], which holds the pause and waits
	 * the rest after the resume. A run already paused when the gap began (a step-time window or a stepped event, which
	 * run while paused) waits the gap through, as before, and so does the rest of a cut gap ([cutByPause] `false`): a
	 * pause during the rest is held at the next pause check, so every hold starts in [awaitIfPaused].
	 */
	@Throws(InterruptedException::class)
	private fun awaitPacedGapLocked(
		end: Double,
		gapNanos: Long,
		cutByPause: Boolean
	) {
		var remaining = gapNanos
		var honourPause = cutByPause && !pausedBacking
		while (remaining > 0L) {
			if (honourPause && pauseHolds()) {
				val reached = pacedSimulationTime()
				pacedGap = PacedGap(reached, 0.0, nanoTime(), 0L)
				cutGap = CutGap(reached, end, remaining)
				return
			}
			remaining = unpaused.awaitNanos(remaining)
			if (cutByPause && !pausedBacking) honourPause = true
		}
	}

	/** Whether a pause holds the simulation thread: paused, and no step is requested. Guarded by [lock]. */
	private fun pauseHolds(): Boolean = pausedBacking && !stepEventRequested && stepTimeRequested == null

	/**
	 * The simulated time of the run now, also between events (Issue #1421). Safe from any thread.
	 *
	 * [throttle] records each paced gap with the run's time at its end. Inside a gap the time moves
	 * linearly with the sleep; it never passes the gap's end, and it holds there while the run waits
	 * (paused, or a dispatcher still deciding). A run without pacing (no gap yet) reads 0.
	 */
	fun pacedSimulationTime(): Double {
		val gap = pacedGap
		if (gap.sleepNanos <= 0L) return gap.baseTime + gap.delta
		val fraction = ((nanoTime() - gap.startNanos).toDouble() / gap.sleepNanos).coerceIn(0.0, 1.0)
		return gap.baseTime + fraction * gap.delta
	}

	/** Returns the currently configured [speedMultiplier]. */
	override fun currentSpeedMultiplier(): Double = speedMultiplierBacking

	companion object {
		const val MIN_SPEED: Double = SimulationPacing.MIN_SPEED
		const val MAX_SPEED: Double = SimulationPacing.MAX_SPEED
		const val DEFAULT_SPEED: Double = SimulationPacing.DEFAULT_SPEED

		const val MIN_STEP_TIME_DELTA: Double = 0.001
		const val MAX_STEP_TIME_DELTA: Double = 60.0
		const val DEFAULT_STEP_TIME_DELTA: Double = 1.0

		const val PROP_SPEED_MULTIPLIER: String = "speedMultiplier"
		const val PROP_IS_PAUSED: String = "isPaused"
		const val PROP_STEP_EVENT_REQUESTED: String = "stepEventRequested"
		const val PROP_STEP_TIME_REQUESTED: String = "stepTimeRequested"

		private const val MILLIS_PER_SECOND: Double = SimulationPacing.MILLIS_PER_SECOND
		private const val NANOS_PER_SECOND: Double = 1_000_000_000.0

		private val logger = KotlinLogging.logger {}
	}
}

/** The [DispatcherPacing] an LLM example published in [context] (Issue #1618), else `null`; guarded as below. */
private fun dispatcherPacingOf(context: SimulationContext): DispatcherPacing? =
	runCatching { (context as? DefaultSimulationContext)?.scope?.publishedOrNull<DispatcherPacing>() }.getOrNull()

/**
 * The [DispatcherRuntime] published in [context]'s scope (Issue #1585), or `null`: a context without one, or a test
 * double whose scope is not a real Koin registry (the same guard as the optional bindings of [SimulationRunner]).
 */
private fun dispatcherRuntimeOf(context: SimulationContext): DispatcherRuntime? =
	runCatching { (context as? DefaultSimulationContext)?.scope?.dispatcherRuntimeOrNull() }.getOrNull()
