/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicLong

/**
 * A hand-off between the dispatcher thread and the simulation side that belongs to one run (Issue #1585 PR 2,
 * closing #1571): one context runs once (owner ruling R43), so the run identity is the context, and no run token is
 * needed. Once [endRun] was called, the hand-off refuses every post, counts it in [refusedPosts] and logs it.
 *
 * The [DispatcherRuntime] ends the run of its context's hand-off when it stops; the routed pipeline also ends its
 * hand-off's run when its routing run closes.
 */
interface RunHandOff {
	/** Ends the run: every later post is refused, counted and logged. Idempotent; any thread. */
	fun endRun()

	/** Whether [endRun] was called. */
	val isRunEnded: Boolean

	/** The posts refused because the run had ended. */
	val refusedPosts: Long
}

/**
 * The ended-run state of one [RunHandOff]: the flag, the count of refused posts and their WARN line. Every refused
 * post is logged, because none is expected: a refusal names a driver cycle that outlived its run.
 *
 * @param handOff the hand-off's name in the log line
 */
internal class EndedRunRefusals(
	private val handOff: String
) {
	@Volatile
	var ended: Boolean = false
		private set

	private val refused = AtomicLong(0L)

	/** The posts refused so far. */
	val count: Long get() = refused.get()

	fun end() {
		ended = true
	}

	/** Counts and logs one refused post of [decisions] decision(s) by [author]. */
	fun refuse(
		decisions: Int,
		author: ActionAuthor
	) {
		val total = refused.incrementAndGet()
		logger.warn {
			"$LOG_PREFIX ($handOff): $decisions decision(s) by $author dropped, $total post(s) refused so far; " +
				"one simulation context runs once (Issue #1585)"
		}
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The start of the WARN line of a refused post. */
		const val LOG_PREFIX = "Refused a post to the hand-off of an ended run"
	}
}
