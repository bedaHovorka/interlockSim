/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.testutil

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The injected executor of a [cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime] test: daemon threads as
 * production builds them, recorded so the test can join them afterwards.
 *
 * @param joinGuardMillis bounds every join; it only catches a deadlock, never a run's normal unwind. The heavier
 *   lock-step runs pass a longer guard.
 */
class RecordingThreads(
	private val joinGuardMillis: Long = GUARD_MILLIS
) : (String, Runnable) -> Thread {
	val threads = CopyOnWriteArrayList<Thread>()

	override fun invoke(
		name: String,
		body: Runnable
	): Thread = Thread(body, name).apply { isDaemon = true }.also { threads += it }

	/** Joins every recorded thread; [joinGuardMillis] only bounds a deadlock. */
	fun joinAll() =
		threads.forEach {
			it.join(joinGuardMillis)
			check(!it.isAlive) { "${it.name} still alive" }
		}

	private companion object {
		const val GUARD_MILLIS = 10_000L
	}
}

/**
 * Whether any live thread of the JVM is named [name] or starts with it: with coroutine debugging on, `runBlocking`
 * appends " @coroutine#n" to the thread's name.
 */
fun liveThreadNamed(name: String): Boolean =
	Thread.getAllStackTraces().keys.any { it.isAlive && it.name.startsWith(name) }
