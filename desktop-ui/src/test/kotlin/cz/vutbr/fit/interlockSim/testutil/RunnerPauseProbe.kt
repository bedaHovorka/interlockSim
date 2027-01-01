/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Shared pause-wait probe of the GUI integration tests
*/

package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.gui.SimulationRunner

/** The [SimulationRunner] method that holds a pause. */
private const val PAUSE_WAIT: String = "awaitIfPaused"

/**
 * Whether [thread] is suspended in the runner's pause wait: an untimed wait ([Thread.State.WAITING]) in the pause
 * check before an event ([SimulationRunner.awaitIfPaused]). A throttle's timed wait is
 * [Thread.State.TIMED_WAITING].
 */
fun isSuspendedInPause(thread: Thread): Boolean =
	thread.state == Thread.State.WAITING &&
		thread.stackTrace.any { it.className == SimulationRunner::class.java.name && it.methodName == PAUSE_WAIT }

/** Polls [condition] every [POLL_MS] until it holds; the default timeout of a test method is the deadlock guard. */
fun waitUntil(condition: () -> Boolean) {
	while (!condition()) Thread.sleep(POLL_MS)
}

private const val POLL_MS: Long = 10L
