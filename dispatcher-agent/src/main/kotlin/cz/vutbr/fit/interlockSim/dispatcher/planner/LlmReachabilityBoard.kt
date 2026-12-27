/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

/**
 * Whether the LLM run can reach Ollama, as the dispatcher dock shows it (Issue #1626): "LLM unreachable since T".
 *
 * @property unreachableSince the simulated time of the cycle that turned the line on; `null` while Ollama is reachable
 * @property outages how many times the line turned on in this run; the dock lists one Warnings entry per outage
 * @property outageStarts the T of each outage in order, kept after the line turned off: the latest
 *   [MAX_KEPT_OUTAGE_STARTS] of them, so the start of outage `i` (counted from 0) is at index
 *   `i - (outages - outageStarts.size)` while that is not negative
 */
data class LlmReachability(
	val unreachableSince: Double?,
	val outages: Int,
	val outageStarts: List<Double> = listOfNotNull(unreachableSince)
) {
	/** The T of the last outage; `null` before the first one. */
	val lastOutageSince: Double?
		get() = outageStarts.lastOrNull()

	companion object {
		/** Reachable, no outage yet: the state of a run before its first cycle. */
		val REACHABLE: LlmReachability = LlmReachability(unreachableSince = null, outages = 0)

		/**
		 * How many outage start times one value keeps. The dock reads the board twice a second, so it never falls
		 * this far behind; the bound only keeps a long flapping run's value small.
		 */
		const val MAX_KEPT_OUTAGE_STARTS: Int = 64
	}
}

/**
 * Where the LLM arm publishes whether it can reach Ollama (Issue #1626, agent-architect ruling of 2026-12-12). The
 * writer is `KoogAgentPlanAdapter` on the dispatcher thread, once per cycle ([onCycle]); the dock reads [latest] on
 * the event dispatch thread. One volatile immutable value: no lock, no wait.
 *
 * The rule, cycle by cycle:
 * - a silent cycle with the cause [SilentCycleCause.TRANSPORT] turns the line on (T = that cycle's simulated time),
 *   or keeps it on;
 * - else a cycle that got an HTTP reply from Ollama turns it off, whatever its outcome;
 * - else the state stays: a [SilentCycleCause.BREAKER_OPEN] cycle makes no request, and a deadline miss with no
 *   reply proves nothing either way. So a breaker opened by deadline misses (a slow model) never turns the line on.
 *
 * Ollama lost mid-run is not an end cause: the run goes on with silent cycles until the idle-work trigger judges it.
 *
 * @since Issue #1626 (Goal 9B SP10.6)
 */
class LlmReachabilityBoard {
	/** The current state; [LlmReachability.REACHABLE] until a cycle turned the line on. */
	@Volatile
	var latest: LlmReachability = LlmReachability.REACHABLE
		private set

	/**
	 * One cycle ended at [simTime] with the silent-cycle [cause] (`null`: the cycle acted); [gotReply] says whether
	 * the cycle got at least one HTTP reply from Ollama. Called by the one writer, the dispatcher thread.
	 */
	fun onCycle(
		cause: SilentCycleCause?,
		simTime: Double,
		gotReply: Boolean
	) {
		val current = latest
		latest =
			when {
				cause == SilentCycleCause.TRANSPORT -> {
					if (current.unreachableSince != null) {
						current
					} else {
						LlmReachability(
							simTime,
							current.outages + 1,
							(current.outageStarts + simTime).takeLast(LlmReachability.MAX_KEPT_OUTAGE_STARTS)
						)
					}
				}

				gotReply && current.unreachableSince != null -> {
					current.copy(unreachableSince = null)
				}

				else -> {
					current
				}
			}
	}
}
