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

/**
 * Waits until the monitor thread published the run's STOPPED and cleared the runner (Issue #1586: [stop] returns
 * while the run may still be alive). A condition wait under the caller's own timeout; fails after [boundMillis].
 */
internal fun SimulationController.awaitStopped(boundMillis: Long = AWAIT_STOPPED_BOUND_MILLIS) {
	val deadline = System.nanoTime() + boundMillis * NANOS_PER_MILLI
	while (runner != null) {
		check(System.nanoTime() < deadline) { "the run did not report STOPPED within $boundMillis ms" }
		Thread.sleep(AWAIT_STOPPED_POLL_MILLIS)
	}
}

/** [SimulationController.stop], then [awaitStopped]: the old synchronous stop of a test that needs it. */
internal fun SimulationController.stopAndAwaitStopped(boundMillis: Long = AWAIT_STOPPED_BOUND_MILLIS) {
	stop()
	awaitStopped(boundMillis)
}

private const val AWAIT_STOPPED_BOUND_MILLIS = 30_000L
private const val AWAIT_STOPPED_POLL_MILLIS = 5L
private const val NANOS_PER_MILLI = 1_000_000L
