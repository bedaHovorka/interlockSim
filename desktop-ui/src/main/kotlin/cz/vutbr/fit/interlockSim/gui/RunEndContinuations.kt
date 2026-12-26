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

import io.github.oshai.kotlinlogging.KotlinLogging
import javax.swing.Timer

/**
 * What waits for a run's STOPPED transition in [Frame] (Issue #1586, closing #1549). A Stop returns while the
 * simulation and dispatcher threads may still be alive; the monitor thread publishes the run's one STOPPED once the
 * simulation thread ended and joined the dispatcher thread. Until the STOPPED handler ran, a run is [inFlight]:
 * Start and Start again are refused, the close of a replaced context waits ([whenStopped]), and a window close
 * continues only after the run JSON was written ([closeAfterRun]). The EDT never blocks.
 *
 * **EDT only.**
 *
 * @param fallbackMillis How long a window close waits for STOPPED before it exits without the run JSON: the run
 *   watchdog's grace period (the join bound) plus one second; read when a close begins.
 * @param schedule Runs an action once after a delay on the EDT; a Swing [Timer] in production, replaceable in tests.
 */
internal class RunEndContinuations(
	private val fallbackMillis: () -> Int,
	private val schedule: (delayMillis: Int, action: () -> Unit) -> Unit = ::swingOnce
) {
	private val pending = ArrayDeque<() -> Unit>()

	/** Whether a run was started whose STOPPED transition has not been handled yet. */
	var inFlight: Boolean = false
		private set

	/** A run started: everything after this waits for its STOPPED. */
	fun runStarted() {
		inFlight = true
	}

	/** Runs [action] now when no run is in flight, else once the run's STOPPED was handled, in the order given. */
	fun whenStopped(action: () -> Unit) {
		if (inFlight) pending.addLast(action) else action()
	}

	/**
	 * The STOPPED handler ran (after the run JSON was written): runs the waiting actions in order. One that throws is
	 * logged and the next still runs.
	 */
	fun stopped() {
		inFlight = false
		while (pending.isNotEmpty()) {
			val action = pending.removeFirst()
			runCatching(action).onFailure { e -> logger.error(e) { "An action waiting for the run's STOPPED failed" } }
		}
	}

	/**
	 * The teardown of a window close (Issue #1586 teardown rule). No run in flight: [close] and [exit] at once. A run
	 * in flight: [stop] it, then [close] and [exit] after its STOPPED -- the join, the run JSON, then the context's
	 * scope -- or, when STOPPED does not come within [fallbackMillis], log a WARN and [exit] without the run JSON.
	 * [exit] runs once either way; it runs also when [close] throws.
	 */
	fun closeAfterRun(
		stop: () -> Unit,
		close: () -> Unit,
		exit: () -> Unit
	) {
		if (!inFlight) {
			closeThenExit(close, exit)
			return
		}
		var done = false
		whenStopped {
			if (!done) {
				done = true
				closeThenExit(close, exit)
			}
		}
		stop()
		val bound = fallbackMillis()
		schedule(bound) {
			if (!done) {
				done = true
				logger.warn {
					"The stopped run did not end within $bound ms of the window close; exiting without its run JSON"
				}
				exit()
			}
		}
	}

	private fun closeThenExit(
		close: () -> Unit,
		exit: () -> Unit
	) {
		try {
			close()
		} finally {
			exit()
		}
	}

	private companion object {
		private val logger = KotlinLogging.logger {}

		/** One action after [delayMillis] on the EDT. */
		fun swingOnce(
			delayMillis: Int,
			action: () -> Unit
		) {
			Timer(delayMillis) { action() }.apply { isRepeats = false }.start()
		}
	}
}
