/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	SimulationController — simulation lifecycle logic extracted from Frame (Issue #189)
*/

package cz.vutbr.fit.interlockSim.gui

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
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
 * - [runner] is `@Volatile` so the monitor thread reads a fresh value when [stop]
 *   nulls it.
 * - Callbacks are invoked on whichever thread performs the lifecycle change.
 *
 * @param onStateChanged Callback for lifecycle state updates. Invoked on the same
 *   thread that performs the state change (caller thread for [start]/[stop], monitor
 *   thread for natural completion).
 * @param onSpeedChanged Callback for speed indicator updates. Invoked on the thread
 *   that emits the speed change; callers are responsible for EDT marshalling as needed.
 * @param onCompleted Callback invoked when the simulation finishes naturally on the
 *   monitor thread. Defaults to a no-op.
 * @since 2026-04-20 (extracted from Frame for testability)
 * @see Frame
 */
internal class SimulationController(
	private val onStateChanged: (SimulationStatus) -> Unit = {},
	private val onSpeedChanged: (Double) -> Unit = {},
	private val onCompleted: () -> Unit = {}
) {
	/**
	 * The currently active runner, or `null` when no simulation is running.
	 *
	 * `@Volatile` ensures the monitor thread reads a fresh value after [stop] nulls it.
	 *
	 * Internal setter as a test seam (Issue #1331): [Frame]'s warning tests install a paused
	 * runner and pin which severity resumes it — same contract shape as the `#1335` flip of
	 * `MultiTrainLoop.enableRealTimeSync` away from reflection.
	 */
	@Volatile
	var runner: SimulationRunner? = null
		internal set

	/**
	 * `true` when the most recent [SimulationStatus.STOPPED] emission was caused by the
	 * simulation finishing naturally (monitor thread detected completion); `false` when it
	 * was caused by an explicit [stop] call.
	 *
	 * Set synchronously, on the same thread that is about to invoke [onStateChanged] with
	 * [SimulationStatus.STOPPED], immediately before that call. Callers that read this from
	 * inside their [onStateChanged] callback — before doing any further thread-hopping (e.g.
	 * `SwingUtilities.invokeLater`) — observe the value for the transition they are handling,
	 * with no race: on the natural-completion path the field write and the [onStateChanged]
	 * call happen sequentially on the monitor thread; any subsequent hand-off to another
	 * thread (e.g. the EDT) is safe because it happens after the write completed.
	 *
	 * @since Issue #845 (SP2c.22 follow-up — distinguishing [RunEndCause] equivalents at the
	 *   Frame level; see `Frame.kt`'s `onStateChanged` wiring)
	 */
	@Volatile
	var lastStopWasNatural: Boolean = false
		private set

	/**
	 * The final paced simulation time of the most recent run, captured on the thread performing the
	 * STOPPED transition before [runner] is cleared (PR #1430 review: the clock's final refresh at
	 * STOPPED reads it, because `runner` is already gone). `0.0` when the run published no paced
	 * gap; the clock ratchets over both readings, so the neutral value stays neutral.
	 *
	 * Same read protocol as [lastStopWasNatural]: written on the same thread that is about to
	 * invoke [onStateChanged] with STOPPED, read by the callback synchronously before any
	 * thread-hopping, so a later run's capture can never leak into an earlier transition.
	 */
	@Volatile
	var lastRunFinalPacedTime: Double = 0.0
		private set

	/**
	 * The failure that ended the most recent run (Issue #1112): [SimulationRunner.lastFailure], a process
	 * failure, the kernel's retry bound or a run-watchdog stop (Issue #1485, recorded with its own end cause),
	 * captured with the natural STOPPED transition — and, since the
	 * PR #1518 review, also by a [stop] that arrives after the simulation thread already failed on its
	 * own, which publishes the runner's captured failure instead of wiping it. `null` after a manual
	 * [stop] of a run still in flight (an interrupt-surfaced failure is not a run failure — see
	 * [stop]) or a run that ended without one. Same read protocol as [lastStopWasNatural].
	 */
	@Volatile
	var lastRunFailure: SimulationException? = null
		private set

	/**
	 * The last simulated time of a run whose thread the engine-liveness watchdog abandoned
	 * ([SimulationRunner.abandonedAt], Issue #1485), `null` for every run that ended otherwise, a stall whose run
	 * returned included. Published with [lastRunFailure] by both STOPPED publishers; same read protocol.
	 */
	@Volatile
	var lastRunAbandonedAt: Double? = null
		private set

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
	 * multiplier, pause); on stop/completion the delegate is reset to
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
	 * Current effective speed: the live runner's speed when a simulation is running,
	 * otherwise the stored [desiredSpeed] that will be applied on the next [start].
	 */
	val speed: Double get() = runner?.speedMultiplier ?: desiredSpeed

	/**
	 * Start the simulation for [context].
	 *
	 * Idempotent: if a simulation is already running this is a no-op.
	 *
	 * Steps:
	 * 1. Creates [SimulationRunner] wrapping [context].
	 * 2. Calls [SimulationRunner.start] **synchronously** (before the monitor thread) to
	 *    eliminate the race condition where [stop] could be invoked before the monitor
	 *    thread has a chance to start the runner.
	 * 3. Emits [SimulationStatus.RUNNING] via [onStateChanged].
	 * 4. Launches a daemon "SimulationMonitor" thread that polls [SimulationRunner.isRunning]
	 *    and on completion emits [SimulationStatus.STOPPED] and invokes [onCompleted].
	 *
	 * @param context The simulation context to run.
	 */
	fun start(context: SimulationContext) {
		val existing = runner
		if (existing != null && existing.isRunning()) {
			logger.debug { "start ignored — simulation already running" }
			return
		}

		// Clean up any stale speed listener from a previous run that finished naturally
		// (monitor thread may still be in its finally block when we get here).
		if (existing != null && !existing.isRunning()) {
			cleanupSpeedListener(existing)
		}

		val newRunner = SimulationRunner(context)
		newRunner.speedMultiplier = desiredSpeed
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

		launchMonitorThread(newRunner)
	}

	/**
	 * Launch a daemon "SimulationMonitor" thread that polls [newRunner] for completion
	 * and dispatches callback notifications when done.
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
							runner = null
							speedControllable = null
							detachAgentPacing()
							onSpeedChanged(SimulationRunner.DEFAULT_SPEED)
							lastRunFailure = newRunner.lastFailure
							lastRunAbandonedAt = newRunner.abandonedAt
							lastStopWasNatural = true
							onStateChanged(SimulationStatus.STOPPED)
							onCompleted()
						}
					}
				},
				"SimulationMonitor"
			)
		monitorThread.isDaemon = true
		monitorThread.start()
	}

	/**
	 * Stop a running simulation and emit [SimulationStatus.STOPPED].
	 *
	 * A stop that arrives after the simulation thread has already failed on its own — before the
	 * monitor thread could publish the transition — publishes the runner's captured failure as the
	 * run's [lastRunFailure] instead of wiping it, so the run records
	 * [RunEndCause.PROCESS_FAILED]/[RunEndCause.ENGINE_RETRY_BOUND] (or a watchdog end cause, Issue #1485) rather than
	 * [RunEndCause.MANUAL_STOP] (PR #1518 review). A stop of a run still in flight records no
	 * failure — not even one the interrupt itself surfaces afterwards, because the capture happens
	 * before [SimulationRunner.stop] interrupts the runner.
	 *
	 * Safe to call when no simulation is running (no-op in that case).
	 */
	fun stop() {
		val r = runner ?: return
		// PR #1518 review (second finding): a manual stop can arrive after the simulation thread
		// has already failed but before launchMonitorThread publishes the STOPPED transition: the
		// runner is still installed although r.isRunning() is false, and r.lastFailure already
		// holds the ProcessFailedException/EngineRetryBoundException the monitor would have
		// published with the natural path. Capture it here so the Frame records the specific
		// failure cause, not MANUAL_STOP — and capture it BEFORE the interrupt below, because the
		// interrupt a manual stop issues can itself surface from the dying run as a failure; that
		// one belongs to a run the user stopped and is deliberately not recorded. The capture is a
		// single volatile read on a value whose write the monitor never races past this point:
		// stop() clears the runner, so the monitor's `runner === newRunner` guard skips its own
		// publication and there is one transition point.
		// Accepted residuals (PR #1518 review round 2): a stop landing between the simulation
		// thread's exceptional return from run() and its single lastFailure write still records
		// MANUAL_STOP, and — pre-existing — the monitor's `runner === newRunner` guard can pass
		// inside stop()'s r.stop() → runner = null tail and publish an interrupt-surfaced failure
		// as PROCESS_FAILED for a run the user stopped (full record with the controller).
		// The two separate volatile reads of lastFailure and abandonedAt can see an abandon land between them
		// (the real fix, if ever wanted, is one immutable pair).
		val capturedRunnerFailure = r.lastFailure
		val capturedAbandonedAt = r.abandonedAt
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
		// Capture the run's final paced position before the runner goes away (PR #1430
		// review): the interrupt unwinds the sim thread, and the last published gap's end
		// is the engine's last advanced time, so the clock can show where the run reached.
		lastRunFinalPacedTime = r.pacedSimulationTime()
		runner = null
		speedControllable = null
		detachAgentPacing()
		onSpeedChanged(SimulationRunner.DEFAULT_SPEED)
		lastRunFailure = capturedRunnerFailure
		lastRunAbandonedAt = capturedAbandonedAt
		lastStopWasNatural = false
		onStateChanged(SimulationStatus.STOPPED)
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
