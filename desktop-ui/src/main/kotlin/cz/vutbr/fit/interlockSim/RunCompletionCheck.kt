/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.context.watchdog.PREFLIGHT_FAILED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter

/**
 * How a headless simulation run ended, and the process exit code that reports it.
 *
 * @property exitCode Process exit status for this outcome.
 *
 * @since Issue #847 (round 3)
 */
enum class RunOutcome(
	val exitCode: Int
) {
	/** Simulated time reached the requested end time. */
	COMPLETED(0),

	/**
	 * The run stopped short of the requested end time — the kDisco event queue drained because
	 * every process terminated or blocked permanently. A deadlock is the usual cause.
	 *
	 * This is the only outcome that forces a non-zero process exit, because it is the only one that
	 * is silent otherwise: a usage error already prints its own diagnosis.
	 */
	TERMINATED_EARLY(1),

	/**
	 * No simulation ran: bad arguments, an unknown example name, or an exception during setup.
	 *
	 * Kept distinct from [TERMINATED_EARLY] because it is not a deadlock and must not be counted as
	 * one. In `sim` mode `main` exits with this code (Issue #2015, owner ruling). In `example` mode it
	 * deliberately does **not** exit on it, preserving the pre-existing behaviour of its usage-error paths
	 * (diagnosis logged, process exits 0).
	 */
	NOT_STARTED(2),

	/**
	 * The run watchdog's engine-liveness trigger ended the run: simulated time stopped advancing while wall time ran
	 * past the budget (Issue #1485, ruling R4). Exit code 3 ([ENGINE_STALLED_EXIT_CODE]) on JVM and native alike,
	 * also when the cancelled run returned within the grace period, so one cause maps to one code and a sweep can
	 * tell a stall from a deadlock or a crash.
	 */
	ENGINE_STALLED(ENGINE_STALLED_EXIT_CODE),

	/**
	 * The LLM run preflight failed (Issue #1626): the model cannot call tools, or Ollama is down at start. No run
	 * started and no run JSON is written; exit code 5 ([PREFLIGHT_FAILED_EXIT_CODE]).
	 */
	PREFLIGHT_FAILED(PREFLIGHT_FAILED_EXIT_CODE)
}

/**
 * Maps a headless [RunOutcome] onto the [RunEndCause] recorded in the run's persisted JSON.
 *
 * #846's aggregator passes a run only when `completedNaturally`, which it derives from this cause.
 * Mapping a deadlocked run to [RunEndCause.NATURAL_COMPLETION] would therefore score it as a
 * **passing** data point — the same measurement-validity failure round 3's exit-code work removed,
 * reintroduced one layer up.
 *
 * - [RunOutcome.COMPLETED] → [RunEndCause.NATURAL_COMPLETION]
 * - [RunOutcome.TERMINATED_EARLY] → [RunEndCause.TERMINATED_EARLY] — the kDisco event queue
 *   drained before the requested horizon (deadlock or early process exit). This is deliberately
 *   distinct from [RunEndCause.TIMEOUT_ABORT], which is reserved for the sweep driver killing the
 *   JVM on wall-clock. See Issue #909 for the disambiguation rationale.
 * - [RunOutcome.NOT_STARTED] → [RunEndCause.CRASH] — setup failed, so no simulation ran.
 *   Unreachable in practice, since nothing is persisted when no context was built.
 *
 * [RunEndCause.PROCESS_FAILED] and [RunEndCause.ENGINE_RETRY_BOUND] (Issue #1112) are not produced here:
 * a run a process failure or the kernel's retry bound ended exits as [RunOutcome.TERMINATED_EARLY], and
 * `Main.runAndReport`, which caught the failure, records the more specific cause in the run JSON. The same holds
 * for [RunEndCause.DISPATCHER_IDLE] (Issue #1485, the run watchdog's idle-work trigger).
 * - [RunOutcome.ENGINE_STALLED] → [RunEndCause.ENGINE_STALLED] (Issue #1485, the run watchdog's engine-liveness
 *   trigger), with its own exit code.
 * - [RunOutcome.PREFLIGHT_FAILED] → [RunEndCause.CRASH] (Issue #1626) — unreachable in practice, like
 *   [RunOutcome.NOT_STARTED]: no run started, so nothing is persisted; there is no new end cause.
 *
 * @since Issue #847 round 4 (PR #891); updated Issue #909 (disambiguate TERMINATED_EARLY), Issue #1112
 */
fun RunOutcome.toRunEndCause(): RunEndCause =
	when (this) {
		RunOutcome.COMPLETED -> RunEndCause.NATURAL_COMPLETION
		RunOutcome.TERMINATED_EARLY -> RunEndCause.TERMINATED_EARLY
		RunOutcome.NOT_STARTED -> RunEndCause.CRASH
		RunOutcome.ENGINE_STALLED -> RunEndCause.ENGINE_STALLED
		RunOutcome.PREFLIGHT_FAILED -> RunEndCause.CRASH
	}

/**
 * Decides whether a headless run actually finished (Issue #847 round 3, PR #891 defect C).
 *
 * ## The problem
 *
 * A deadlocked headless run is currently indistinguishable from a successful one. kDisco's
 * `Simulation.run()` breaks out of its loop when the event queue drains (`Simulation.kt:138`) and
 * then returns `true` unconditionally (`:187`), exactly as it does on reaching the end time — and
 * the caller discards the value anyway. `Main.main` has no `exitProcess`, so the JVM exits 0 on
 * every path, including a swallowed exception. `ThrottlingSimulationController.requestPause()` is a
 * documented no-op, so even a CRITICAL `CollisionWarning` produces no observable effect.
 *
 * Round 2's third verification run of PR #891 ended at simTime 72.0 s of a requested 600 s and
 * still exited 0. That is not only a diagnosis problem: #847's unattended N-run sweep would record
 * such a run as a valid data point.
 *
 * ## The signal
 *
 * Reached-versus-requested simulated time. It is available on every headless path without reading
 * anything private — the caller tracks it from the same `PropertyChangeEvent` stream `TextReporter`
 * consumes. The rule itself is [RunRecordJsonWriter.reachedHorizon] in `:core`, which the run JSON and the
 * native binary use too (Issue #1990).
 *
 * A healthy run does not stop at exactly the end time (`ShuntingLoop.interLoopSleep` calls `env.stop()`
 * once its work is done; the rule-based baseline of round 3 ended at 597.2 s of 600 s), so a shortfall of
 * up to 5 % or 1 s, whichever is more, counts as complete.
 *
 * This deliberately does not try to diagnose *why* a run stopped early. Distinguishing a deadlock
 * from a stalled admission queue needs simulation-internal state; the exit code only has to make
 * the failure impossible to miss.
 *
 * @since Issue #847 (round 3)
 */
object RunCompletionCheck {
	/**
	 * Classifies a finished run.
	 *
	 * For a [requestedEndTime] under 1 s the 1 s floor of the tolerance dominates, so any non-negative
	 * [reachedSimTime] returns [RunOutcome.COMPLETED].
	 *
	 * @param reachedSimTime Highest simulated time observed during the run.
	 * @param requestedEndTime End time the run was launched with; must be positive.
	 * @throws IllegalArgumentException if [requestedEndTime] is not positive.
	 */
	fun evaluate(
		reachedSimTime: Double,
		requestedEndTime: Double
	): RunOutcome {
		require(requestedEndTime > 0.0) {
			"requestedEndTime must be positive, was $requestedEndTime"
		}
		return if (RunRecordJsonWriter.reachedHorizon(reachedSimTime, requestedEndTime)) {
			RunOutcome.COMPLETED
		} else {
			RunOutcome.TERMINATED_EARLY
		}
	}
}
