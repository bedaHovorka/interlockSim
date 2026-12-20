/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import kotlinx.atomicfu.atomic

/**
 * Why one run ended, as the host records it (Issue #1586, closing #1549). kDisco 0.7.0 has no single place that says
 * why a run ended -- a user stop and a process failure set the same flag -- so the host keeps its own cause. One
 * immutable value replaces the three separate fields a GUI run was put together from.
 *
 * @property stoppedByUser `true` for a run the user stopped ([USER_STOP]), `false` for a run that ended on its own.
 * @property failure The failure that ended the run (a process failure, a run-watchdog stop, the kernel's retry
 *   bound, an abandoned run); `null` for a user stop and for a run that ended without one.
 * @property abandonedAt The last simulated time of a run whose thread the engine-liveness watchdog abandoned; `null`
 *   for every other run. Written in one value with [failure], or with [stoppedByUser] for a user stop whose thread
 *   then had to be abandoned, so a reader never sees a half-written end.
 */
class HostRunEnd private constructor(
	val stoppedByUser: Boolean,
	val failure: SimulationException?,
	val abandonedAt: Double?
) {
	override fun toString(): String =
		when {
			stoppedByUser && abandonedAt != null -> "HostRunEnd(user stop, abandoned at t=$abandonedAt)"
			stoppedByUser -> "HostRunEnd(user stop)"
			abandonedAt != null -> "HostRunEnd(abandoned at t=$abandonedAt: $failure)"
			failure != null -> "HostRunEnd(failed: $failure)"
			else -> "HostRunEnd(ended on its own)"
		}

	companion object {
		/** The run the user stopped. */
		val USER_STOP: HostRunEnd = HostRunEnd(stoppedByUser = true, failure = null, abandonedAt = null)

		/** A run that ended on its own, with the [failure] that ended it or `null`. */
		fun ended(failure: SimulationException?): HostRunEnd =
			HostRunEnd(stoppedByUser = false, failure = failure, abandonedAt = null)

		/** A user-stopped run whose spinning thread was then abandoned at the simulated time [at] (#1673 review). */
		fun userStopAbandoned(at: Double): HostRunEnd = HostRunEnd(stoppedByUser = true, failure = null, abandonedAt = at)

		/** A run whose spinning thread was abandoned at the simulated time [at] with [failure]. */
		fun abandoned(
			failure: SimulationException,
			at: Double
		): HostRunEnd = HostRunEnd(stoppedByUser = false, failure = failure, abandonedAt = at)
	}
}

/**
 * The one end cause of one run (Issue #1586, closing #1549): the first writer wins and later writers are ignored, in
 * one atomic step (atomicfu: `:core` `commonMain` may not use `java.util.concurrent`).
 *
 * Writers: the user stop (written before the stop interrupts the run, so a failure that interrupt surfaces is never
 * the first writer), the simulation thread's process failure and run-watchdog stop (on that thread the first of them
 * stops the kernel and keeps today's precedence: a process failure is recorded only while no other cause was), the
 * context's own graceful stop and error stop ([DefaultSimulationContext.errorStop]: an error is the run's one end
 * cause, Issue #1724), and the run owner's record of how `run()` returned. The engine-liveness watchdog's
 * abandon ([recordAbandon]) is the one later writer that changes a cause: it replaces the simulation thread's own,
 * and it attaches its time to a user stop, which stays the cause.
 */
class FirstRunEnd {
	private val cell = atomic<HostRunEnd?>(null)

	/** The end cause, or `null` while no writer recorded one. */
	val value: HostRunEnd? get() = cell.value

	/** Whether a writer recorded the end cause. */
	val isWritten: Boolean get() = cell.value != null

	/** Records [end] when no cause was recorded yet; returns whether this writer was the first. */
	fun record(end: HostRunEnd): Boolean = cell.compareAndSet(null, end)

	/**
	 * Records the abandon of a spinning run thread at the simulated time [at] with [failure]: it replaces the
	 * simulation thread's own cause; after a user stop the user stop stays the cause and carries [at], so the host
	 * persists the engine-stall record of a kernel that still runs (#1673 review). Returns whether it was recorded;
	 * a user stop already abandoned keeps its first abandon time.
	 */
	fun recordAbandon(
		failure: SimulationException,
		at: Double
	): Boolean {
		while (true) {
			val current = cell.value
			val next =
				when {
					current?.stoppedByUser != true -> HostRunEnd.abandoned(failure, at)
					current.abandonedAt == null -> HostRunEnd.userStopAbandoned(at)
					else -> return false
				}
			if (cell.compareAndSet(current, next)) return true
		}
	}
}
