/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * A daemon thread that reads [ShuntingLoop.latestDispatchLoopSnapshot] in a tight loop while the simulation
 * thread runs, for the tests that compare off-thread reads with a simulation-thread record.
 *
 * **The reader side never waits:** its loop has no lock, no park and no handshake, and a subclass must not add
 * one - `PlanningSnapshotOffThreadPrahaTest` asserts it with the JVM's thread statistics. Only the simulation
 * thread waits, in [awaitTick], and that wait is bounded.
 *
 * What a subclass collects in its hooks is safe to read only after [stopAndJoin].
 *
 * @since Issue #1821
 */
abstract class DispatchLoopReaderThread(
	private val loop: ShuntingLoop,
	threadName: String
) {
	private val lastTickSeen = AtomicLong(-1L)
	private val done = AtomicBoolean(false)
	private val failureRef = AtomicReference<Throwable?>(null)
	private val thread = Thread(::pump, threadName).apply { isDaemon = true }

	val failure: Throwable? get() = failureRef.get()
	val isAlive: Boolean get() = thread.isAlive

	fun start() = thread.start()

	fun stopAndJoin() {
		done.set(true)
		thread.join(TimeUnit.SECONDS.toMillis(JOIN_TIMEOUT_SECONDS))
	}

	/**
	 * Waits on the simulation thread until the reader has handled [tick], at most [HANDSHAKE_TIMEOUT_SECONDS]; it
	 * returns quietly on time-out or when the reader is dead (a test asserts its coverage by count, and a dead
	 * reader through [failure]).
	 */
	fun awaitTick(tick: Long) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANDSHAKE_TIMEOUT_SECONDS)
		while (lastTickSeen.get() < tick && System.nanoTime() < deadline && thread.isAlive && failureRef.get() == null) {
			LockSupport.parkNanos(HANDSHAKE_POLL_NANOS)
		}
	}

	/** Runs on the reader thread, directly before its read loop. */
	protected open fun onLoopStart() = Unit

	/** Runs on the reader thread on every iteration, also when [published] is the snapshot of the one before. */
	protected abstract fun onRead(published: DispatchLoopSnapshot)

	/** Runs on the reader thread, directly after its read loop. */
	protected open fun onLoopEnd() = Unit

	private fun pump() {
		try {
			onLoopStart()
			while (!done.get()) {
				val published = loop.latestDispatchLoopSnapshot()
				onRead(published)
				// After the hook: awaitTick promises that the read of the tick is done.
				lastTickSeen.set(published.tick)
				Thread.onSpinWait()
			}
			onLoopEnd()
		} catch (t: Throwable) {
			failureRef.set(t)
		}
	}

	companion object {
		/** The simulation thread waits for the reader on every tick that this number divides. */
		const val HANDSHAKE_EVERY = 5L
		const val HANDSHAKE_TIMEOUT_SECONDS = 10L
		private const val HANDSHAKE_POLL_NANOS = 100_000L
		private const val JOIN_TIMEOUT_SECONDS = 30L
	}
}
