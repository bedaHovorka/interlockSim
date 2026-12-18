/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime

/** Test helpers for the dispatcher thread a [DispatcherRuntime] runs (Issue #1585). */
object DispatcherThreads {
	/**
	 * The live dispatcher threads. With coroutine debugging on, `runBlocking` appends " @coroutine#n" to the name, so
	 * the name is matched as a prefix.
	 */
	fun live(): List<Thread> =
		Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith(DispatcherRuntime.DRIVER_THREAD_NAME) }

	/** Joins every live dispatcher thread; [guardMillis] only bounds a deadlock. Returns the threads still alive. */
	fun joinAll(guardMillis: Long): List<Thread> {
		live().forEach { it.join(guardMillis) }
		return live()
	}
}
