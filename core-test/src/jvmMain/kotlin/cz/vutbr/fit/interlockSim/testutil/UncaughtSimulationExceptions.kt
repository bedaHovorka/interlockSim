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

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Records the exceptions a kDisco process lets escape during a simulation run (Issue #1025).
 *
 * On a bare kDisco `Simulation`, kotlinx-coroutines hands an uncaught process exception to the current
 * thread's `UncaughtExceptionHandler`, which prints `Exception in thread ...`, and the simulation goes on
 * without that process. Until Issue #1112 that was also true of `DefaultSimulationContext.run()`; since
 * then the context handles a process failure through kDisco's `onProcessFailure`, ends the run and throws
 * a `ProcessFailedException`, so under a context only what kDisco does not report to that listener can
 * still escape here (a throwing failure listener, a failure during the teardown after the event loop).
 * This helper installs a recording handler on the calling thread for the duration of [block] and returns
 * what escaped.
 *
 * Lives in `:core-test` so `:core` and `:dispatcher-agent` tests share one copy, the same move
 * [NavigationDecoratingContext] made (Issue #947).
 */
object UncaughtSimulationExceptions {
	/** The value [block] returned and every exception a process let escape while it ran. */
	class Result<T>(
		val value: T,
		val uncaught: List<Throwable>
	)

	fun <T> record(block: () -> T): Result<T> {
		val thread = Thread.currentThread()
		val previous: Thread.UncaughtExceptionHandler? = thread.uncaughtExceptionHandler
		val uncaught = CopyOnWriteArrayList<Throwable>()
		thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e -> uncaught += e }
		try {
			return Result(block(), uncaught.toList())
		} finally {
			thread.uncaughtExceptionHandler = previous
		}
	}
}
