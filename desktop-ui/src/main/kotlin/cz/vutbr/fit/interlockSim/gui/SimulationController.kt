/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	SimulationController — simulation lifecycle logic extracted from Frame (Issue #189)
*/

package cz.vutbr.fit.interlockSim.gui

import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.HostRunEnd
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DelegatingSimulationController
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.SpeedControllable
import io.github.oshai.kotlinlogging.KotlinLogging
import java.beans.PropertyChangeListener

/**
 * Manages the simulation lifecycle on behalf of [Frame] (Issue #189).
 *
 * Encapsulates all simulation-runner state so that the logic can be unit-tested
 * independently of the Swing [Frame] window hierarchy (which requires a display).
 *
 * ## Responsibilities
 * - Creating and owning the [SimulationRunner] instance
 * - Starting the runner synchronously (before the monitor thread) to prevent the
 *   race condition where [stop] is called before the monitor thread starts the runner
 * - Polling for completion on a daemon "SimulationMonitor" thread
 * - Reporting lifecycle and speed changes via callbacks
 *
 * ## Thread Safety
 * - [start] and [stop] are designed to be called from the same thread. They are NOT
 *   thread-safe for concurrent calls from different threads; external callers are
 *   responsible for serialization.
 * - [runner] is `@Volatile`: the monitor thread clears it when it publishes STOPPED.
 * - Callbacks are invoked on whichever thread performs the lifecycle change.
 *
 * @param onStateChanged Callback for lifecycle state updates. RUNNING is invoked on the thread that calls
 *   [start]; STOPPED only on the monitor thread, once per run, after the simulation thread ended (Issue #1586).
 * @param onSpeedChanged Callback for speed indicator updates. Invoked on the thread
 *   that emits the speed change; callers are responsible for EDT marshalling as needed.
 * @param onCompleted Callback invoked on the monitor thread after the STOPPED emission of every run end.
 *   Defaults to a no-op.
 * @since 2026-04-20 (extracted from Frame for testability)
 * @see Frame
 */
internal class SimulationController(
	private val onStateChanged: (SimulationStatus) -> Unit = {},
	private val onSpeedChanged: (Double) -> Unit = {},
	private val onCompleted: () -> Unit = {}
) {
	/**
	 * The currently installed runner: from [start] until the monitor thread published the run's STOPPED (Issue #1586:
	 * cleared after the STOPPED callbacks returned), `null` otherwise.
	 *
	 * `@Volatile`: the monitor thread clears it.
	 *
	 * Internal setter as a test seam (Issue #1331): [Frame]'s warning tests install a paused
	 * runner and pin which severity resumes it — same contract shape as the `#1335` flip of
	 * `MultiTrainLoop.enableRealTimeSync` away from reflection.
	 */
	@Volatile
	var runner: SimulationRunner? = null
		internal set

	/**
	 * The one end cause of the most recent run (Issue #1586, closing #1549): [SimulationRunner.runEnd] as the run
	 * left it -- a user stop, the failure that ended the run (a process failure, the kernel's retry bound, a
	 * run-watchdog stop, an abandoned run with its time), or the run ending on its own; `null` while no writer
	 * recorded one. Published by the monitor thread, the only [SimulationStatus.STOPPED] publisher, once the
	 * simulation thread has ended (and with it the bounded join of the dispatcher thread), on the same thread that is
	 * about to invoke [onStateChanged] with STOPPED, immediately before that call. Callers that read it from inside
	 * their [onStateChanged] callback, before any thread hop, observe the value of the transition they handle.
	 * Replaces the three fields a GUI run end was put together from (`lastStopWasNatural`, `lastRunFailure`,
	 * `lastRunAbandonedAt`), which two threads could publish.
	 */
	@Volatile
	var lastRunEnd: HostRunEnd? = null
		private set

	/**
	 * The join bound when the join of the dispatcher thread at the most recent run's end timed out (Issue #1586),
	 * else `null`; the run JSON records it as `dispatcherJoinTimeoutSeconds`. Same read protocol as [lastRunEnd].
	 */
	@Volatile
	var lastRunJoinTimeoutSeconds: Double? = null
		private set

	/**
	 * The final paced simulation time of the most recent run, captured on the monitor thread before [runner] is
	 * cleared (PR #1430 review: the clock's final refresh at STOPPED reads it, because `runner` is already gone).
	 * `0.0` when the run published no paced gap; the clock ratchets over both readings, so the neutral value stays
	 * neutral. Same read protocol as [lastRunEnd].
	 */
	@Volatile
	var lastRunFinalPacedTime: Double = 0.0
		private set

	/**
	 * The join bound of the dispatcher thread for the next runs, in seconds (Issue #1586); `null` (the default) takes
	 * the run watchdog's grace period. A test seam: a test sets a few milliseconds ([SimulationRunner.joinBoundOverride]).
	 */
	@Volatile
	internal var joinBoundOverride: Double? = null

	/** Listener registered on the active runner for speed changes; removed on stop. */
	private var speedListener: PropertyChangeListener? = null

	/**
	 * Reference to the running main process when it implements [SpeedControllable]
	 * (e.g. [cz.vutbr.fit.interlockSim.sim.ShuntingLoop]). `setSpeed` propagates
	 * speed changes here so the simulation thread's wall-clock pacing actually
	 * tracks the GUI controls — without this link the runner-side `speedMultiplier`
	 * is dead-state w.r.t. RealTimeSynch.
	 */
	@Volatile
	private var speedControllable: SpeedControllable? = null

	/**
	 * SP4.2 (Issue #564): the context-scoped [DelegatingSimulationController] that paces
	 * the dispatcher-agent loop. While a simulation is running, its delegate is the live
	 * [SimulationRunner] so the agent loop follows the existing real-time sync (speed
	 * multiplier; in Pause the loop works on the observations of steps, Issue #1954); on stop/completion the delegate is reset to
	 * [NoOpSimulationController]. `null` when the context has no dispatcher agent wired.
	 */
	@Volatile
	private var agentPacing: DelegatingSimulationController? = null

	/**
	 * Desired speed multiplier applied to new and currently running simulations.
	 *
	 * Stored so that a speed selection before [start] is honoured once the runner is created.
	 */
	private var desiredSpeed: Double = SimulationRunner.DEFAULT_SPEED

	/**
	 * Whether the next [start] begins paused (Issue #1729 F1): the new runner is paused before its thread starts, so the
	 * run holds at its first before-event hook until Resume or a step, and an operator can set SEMI_AUTO before the
	 * first row. Consumed by that start: a Start again runs at once. A start that throws before the run thread started
	 * keeps it. The flag belongs to the thread that calls [start]: it is read and cleared there.
	 */
	var startPaused: Boolean = false

	/**
	 * Current effective speed: the live runner's speed when a simulation is running,
	 * otherwise the stored [desiredSpeed] that will be applied on the next [start].
	 */
	val speed: Double get() = runner?.speedMultiplier ?: desiredSpeed

	/**
	 * Start the simulation for [context].
	 *
	 * Idempotent: while a run is installed -- running, or stopped but its STOPPED transition not yet published by
	 * the monitor thread (Issue #1586) -- this is a no-op.
	 *
	 * Steps:
	 * 1. Creates [SimulationRunner] wrapping [context].
	 * 2. Calls [SimulationRunner.start] **synchronously** (before the monitor thread) to
	 *    eliminate the race condition where [stop] could be invoked before the monitor
	 *    thread has a chance to start the runner.
	 * 3. Emits [SimulationStatus.RUNNING] via [onStateChanged].
	 * 4. Launches a daemon "SimulationMonitor" thread that polls [SimulationRunner.isRunning]
	 *    and on every run end emits [SimulationStatus.STOPPED] and invokes [onCompleted].
	 *
	 * A start that throws (Issue #2015) is passed on to the caller. Before the simulation thread started, nothing
	 * is kept and no callback follows; after it started, the run is stopped and the monitor thread publishes STOPPED.
	 *
	 * @param context The simulation context to run.
	 */
	fun start(context: SimulationContext) {
		val existing = runner
		if (existing != null) {
			// Issue #1586: the monitor thread publishes the run's one STOPPED and only then clears the runner; a
			// start before it would let the old run's STOPPED land on the new run.
			logger.debug {
				if (existing.isRunning()) {
					"start ignored — simulation already running"
				} else {
					"start ignored — the previous run has not reported STOPPED yet"
				}
			}
			return
		}

		val newRunner = SimulationRunner(context)
		var started = false
		try {
			prepareAndStartRunner(context, newRunner)
			started = true
		} finally {
			// Issue #2015: a start that threw leaves nothing behind, so a later start works.
			if (!started) discardUnstartedRunner()
		}

		var announced = false
		try {
			announceRunning(newRunner)
			announced = true
		} catch (t: Throwable) {
			// Issue #2015: recorded before stop(), which would make the run's end a user stop (first writer wins).
			newRunner.runEnd.record(
				HostRunEnd.ended(
					// A fault of the host, not of the run: without a failure the run would read as a natural end.
					RunFailureEnd.failureOf(t) ?: SimulationException("The run start failed after the run began", t, null)
				)
			)
			throw t
		} finally {
			// Issue #2015: the simulation thread already runs, so the run is stopped and the monitor publishes its
			// STOPPED like that of any other run.
			try {
				if (!announced) stop()
			} finally {
				launchMonitorThread(newRunner)
			}
		}
	}

	/** Wires [newRunner] to [context] and starts its simulation thread. */
	private fun prepareAndStartRunner(
		context: SimulationContext,
		newRunner: SimulationRunner
	) {
		newRunner.joinBoundOverride = joinBoundOverride
		newRunner.speedMultiplier = desiredSpeed
		if (startPaused) newRunner.isPaused = true
		runner = newRunner
		val mainProcess = (context as? DefaultSimulationContext)?.mainProcess
		val controllable = mainProcess as? SpeedControllable
		speedControllable = controllable
		controllable?.speedMultiplier = desiredSpeed

		// SP4.2 (Issue #564): pace the dispatcher-agent loop with this run's runner.
		// getOrNull: the binding is absent in Koin setups without :dispatcher-agent's module.
		// The ClassCastException guard covers both (a) test doubles whose scope isn't a real
		// Koin registry (e.g. a relaxed mock) and (b) a genuine Koin misbinding in production.
		// Both surface as ClassCastException from Koin's typed getOrNull cast (getOrNull is an
		// inline extension, so the cast cannot be avoided at the call site). Pacing is an
		// optional seam either way; log so a real misbinding (case b) is observable rather than
		// silently leaving the agent loop unpaced.
		val pacing =
			try {
				(context as? DefaultSimulationContext)?.scope?.getOrNull<DelegatingSimulationController>()
			} catch (e: ClassCastException) {
				logger.warn(e) { "DelegatingSimulationController lookup failed; agent loop will run unpaced" }
				null
			}
		agentPacing = pacing
		pacing?.delegate = newRunner

		// Start synchronously BEFORE enabling the Stop button or launching the monitor
		// thread. This ensures stopSimulation() always has a live thread to interrupt.
		newRunner.start()
		// Issue #2015: consumed only by a run that started.
		startPaused = false
	}

	/** Registers the speed listener of the started [newRunner] and publishes RUNNING. */
	private fun announceRunning(newRunner: SimulationRunner) {
		// Wire speed callback for SimulationRunner speed changes.
		// The listener is removed when the simulation stops (in stop() or monitor finally).
		val listener =
			PropertyChangeListener { evt ->
				val multiplier = evt.newValue as? Double
				if (multiplier == null) {
					logger.debug { "Ignoring unexpected ${SimulationRunner.PROP_SPEED_MULTIPLIER} value: ${evt.newValue}" }
					return@PropertyChangeListener
				}
				onSpeedChanged(multiplier)
			}
		speedListener = listener
		newRunner.addPropertyChangeListener(SimulationRunner.PROP_SPEED_MULTIPLIER, listener)
		onSpeedChanged(newRunner.speedMultiplier)

		onStateChanged(SimulationStatus.RUNNING)
	}

	/** Takes back what [prepareAndStartRunner] wired for a runner that did not start (Issue #2015). */
	private fun discardUnstartedRunner() {
		speedControllable = null
		detachAgentPacing()
		runner = null
	}

	/**
	 * Launch a daemon "SimulationMonitor" thread that polls [newRunner] for completion
	 * and dispatches callback notifications when done. It is the only publisher of
	 * [SimulationStatus.STOPPED] (Issue #1586, closing #1549): for a natural end, a failure, a watchdog stop and a
	 * user [stop] alike, once the simulation thread has ended -- after its finally stopped and joined the dispatcher
	 * thread -- so each run gives exactly one STOPPED emission, with the end cause the run recorded.
	 *
	 * Guards against stale-monitor by checking `runner === newRunner` before mutating
	 * state so that a stop+start cycle cannot clobber the new run's state.
	 */
	private fun launchMonitorThread(newRunner: SimulationRunner) {
		val monitorThread =
			Thread(
				{
					try {
						while (newRunner.isRunning()) {
							Thread.sleep(SIMULATION_POLL_INTERVAL_MS)
						}
					} catch (e: InterruptedException) {
						Thread.currentThread().interrupt()
					} finally {
						// Guard against stale-monitor: if stop() + start(ctxB) ran before
						// this callback executes, runner has been replaced with a new instance.
						// Skip reset to avoid clobbering the new run's state.
						if (runner === newRunner) {
							cleanupSpeedListener(newRunner)
							// Capture the run's final paced position before the runner goes away
							// (PR #1430 review): the clock's final refresh at STOPPED reads it.
							lastRunFinalPacedTime = newRunner.pacedSimulationTime()
							lastRunEnd = newRunner.runEnd.value
							lastRunJoinTimeoutSeconds = newRunner.dispatcherJoinTimeoutSeconds
							speedControllable = null
							detachAgentPacing()
							try {
								onSpeedChanged(SimulationRunner.DEFAULT_SPEED)
								onStateChanged(SimulationStatus.STOPPED)
								onCompleted()
							} finally {
								// Cleared last (Issue #1586): a start refused until here can never put a new run
								// before this run's STOPPED. Also cleared when a reset callback throws (review of
								// #2030): a stuck runner would refuse every later start.
								runner = null
							}
						}
					}
				},
				"SimulationMonitor"
			)
		monitorThread.isDaemon = true
		monitorThread.start()
	}

	/**
	 * Stop a running simulation (Issue #1586, closing #1549). Writes the user stop as the run's end cause first --
	 * before [SimulationRunner.stop] interrupts the run, so a failure that interrupt surfaces is never the first
	 * writer and the run ends as [RunEndCause.MANUAL_STOP]; a failure written before it (the run had already failed)
	 * keeps the run [RunEndCause.PROCESS_FAILED] -- then interrupts the run and returns, while the simulation and
	 * dispatcher threads may still be alive. It emits nothing: the monitor thread publishes the run's one
	 * [SimulationStatus.STOPPED] once the simulation thread has ended. A second call adds nothing.
	 *
	 * Safe to call when no simulation is running (no-op in that case), and on the EDT: it never joins a thread.
	 */
	fun stop() {
		val r = runner ?: return
		r.runEnd.record(HostRunEnd.USER_STOP)
		cleanupSpeedListener(r)
		// Issue #1032: flip the run's liveness flag before the interrupt. The interrupt in
		// r.stop() never reaches ShuntingLoop.interLoopSleep's end-time branch, so without
		// this the flag stays true after the run ended: a late driver cycle would still post
		// its stale decision instead of discarding it (this flag is what the driver's
		// post-plan discard guard reads; the dispatcher thread itself now ends by the
		// runtime stop inside r.stop(), Issue #1585). Safe casts keep this a no-op for
		// non-ShuntingLoop runs (e.g. MultiTrainLoop).
		((r.simulationContext as? DefaultSimulationContext)?.mainProcess as? ShuntingLoop)?.signalStopped()
		r.stop()
	}

	/**
	 * Detach the live runner from the agent-pacing seam (SP4.2, Issue #564).
	 *
	 * Resets the delegate to [NoOpSimulationController] so a still-draining agent-driver
	 * thread never throttles against a stopped runner, and clears the local reference.
	 */
	private fun detachAgentPacing() {
		agentPacing?.delegate = NoOpSimulationController
		agentPacing = null
	}

	/** Removes the speed [PropertyChangeListener] from [r] and clears the reference. */
	private fun cleanupSpeedListener(r: SimulationRunner) {
		speedListener?.let { r.removePropertyChangeListener(SimulationRunner.PROP_SPEED_MULTIPLIER, it) }
		speedListener = null
	}

	/** Returns `true` while the underlying [SimulationRunner] reports running. */
	fun isRunning(): Boolean = runner?.isRunning() ?: false

	/**
	 * Set the simulation speed multiplier.
	 *
	 * Applied immediately to the currently running simulation (if any) and stored
	 * so it is also honoured by the next [start] call.
	 *
	 * @param multiplier Speed factor in [SimulationRunner.MIN_SPEED]..[SimulationRunner.MAX_SPEED].
	 * @throws IllegalArgumentException if [multiplier] is outside the valid range.
	 */
	fun setSpeed(multiplier: Double) {
		require(multiplier in SimulationRunner.MIN_SPEED..SimulationRunner.MAX_SPEED) {
			"speedMultiplier must be in [${SimulationRunner.MIN_SPEED}..${SimulationRunner.MAX_SPEED}], got: $multiplier"
		}
		desiredSpeed = multiplier
		runner?.speedMultiplier = multiplier
		speedControllable?.speedMultiplier = multiplier
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** Poll interval (ms) for the monitor thread to detect simulation completion. */
		internal const val SIMULATION_POLL_INTERVAL_MS: Long = 100L
	}

	/** Simulation lifecycle states emitted via [onStateChanged]. */
	enum class SimulationStatus {
		RUNNING,
		STOPPED
	}
}
