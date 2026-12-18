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

import javax.swing.SwingUtilities

/**
 * Waits off the EDT until the STOPPED handler of the run in flight ran (Issue #1586: [Frame.stopSimulation] returns
 * while the run may still be alive; the monitor thread publishes STOPPED once it ended). Returns at once when no run
 * is in flight. A condition wait; fails after [boundMillis].
 */
internal fun Frame.awaitRunStopped(boundMillis: Long = FRAME_STOPPED_BOUND_MILLIS) {
	check(!SwingUtilities.isEventDispatchThread()) { "awaitRunStopped waits for the EDT; call it off the EDT" }
	val deadline = System.nanoTime() + boundMillis * FRAME_NANOS_PER_MILLI
	while (true) {
		var inFlight = true
		SwingUtilities.invokeAndWait { inFlight = runInFlight }
		if (!inFlight) return
		check(System.nanoTime() < deadline) { "the run did not report STOPPED within $boundMillis ms" }
		Thread.sleep(FRAME_STOPPED_POLL_MILLIS)
	}
}

/** [Frame.stopSimulation] on the EDT, then [awaitRunStopped]: the old synchronous Stop, for tests that need it. */
internal fun Frame.stopSimulationAndAwaitStopped(boundMillis: Long = FRAME_STOPPED_BOUND_MILLIS) {
	SwingUtilities.invokeAndWait { stopSimulation() }
	awaitRunStopped(boundMillis)
}

private const val FRAME_STOPPED_BOUND_MILLIS = 30_000L
private const val FRAME_STOPPED_POLL_MILLIS = 5L
private const val FRAME_NANOS_PER_MILLI = 1_000_000L
