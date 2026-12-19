/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.7 (Issue #1645): the named retry caps of the run record.
 */
package cz.vutbr.fit.interlockSim.sim

/**
 * A count bound that ends the entry of a train or the run, named in the run record when a train reaches it (Issue
 * #1645, `capHits`): a cap hit is never silent. The name is the one the run JSON writes.
 *
 * Only [MAX_ENTRY_ATTEMPTS] counts releases; the two `Train` bounds count 5-second polls of a permanent
 * `NoTopologicalPath` and are named here without being sized from releases (traffic-simulation-expert ruling,
 * 2026-12-14).
 *
 * @property limit The default value of the bound. For [MAX_ENTRY_ATTEMPTS] that is
 *   `MultiTrainLoop.DEFAULT_MAX_ENTRY_ATTEMPTS`, not a loop's configured `maxEntryAttempts`: a loop built with
 *   another cap (tests) is not described by [limit] or [reportThreshold].
 * @since Issue #1645 (Goal 9B SP13.7)
 */
enum class RetryCap(
	val limit: Int
) {
	/** `MultiTrainLoop.maxEntryAttempts`, reached as `MultiTrainLoop.EntryFailureKind.ATTEMPTS_EXHAUSTED`. */
	MAX_ENTRY_ATTEMPTS(MultiTrainLoop.DEFAULT_MAX_ENTRY_ATTEMPTS),

	/** `Train.MAX_ORIGIN_NO_PATH_RETRIES`: no topological path from the origin InOut. */
	MAX_ORIGIN_NO_PATH_RETRIES(Train.MAX_ORIGIN_NO_PATH_RETRIES),

	/** `Train.MAX_MID_JOURNEY_NO_PATH_RETRIES`: no usable path mid-journey. */
	MAX_MID_JOURNEY_NO_PATH_RETRIES(Train.MAX_MID_JOURNEY_NO_PATH_RETRIES);

	/**
	 * The count above which the #1447 LLM arm reports a train to the traffic-simulation-expert: half the default cap
	 * ([limit]). A train above it came close to a cap that means a deadlock, not lateness.
	 */
	val reportThreshold: Int get() = limit / 2
}
