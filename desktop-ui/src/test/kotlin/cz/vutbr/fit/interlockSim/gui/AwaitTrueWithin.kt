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
 * Waits until [condition] holds, polling [POLL_MILLIS], and fails with [message] after [timeoutMillis] (#1673
 * review): a poll loop carries its own deadline instead of leaning on the test's `@Timeout` alone, so a stalled
 * wait names its condition rather than dying as a generic time-out.
 */
internal fun awaitTrueWithin(
	message: String,
	timeoutMillis: Long,
	condition: () -> Boolean
) {
	val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLI
	while (!condition()) {
		check(System.nanoTime() < deadline) { "$message within $timeoutMillis ms" }
		Thread.sleep(POLL_MILLIS)
	}
}

private const val POLL_MILLIS = 5L
private const val NANOS_PER_MILLI = 1_000_000L
