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
 * The last silent cycle of a run, as the dispatcher dock shows it (Issue #1624): "Last cycle: silent (CAUSE) at T,
 * k trains skipped".
 *
 * @property cause the cycle's silent-cycle cause (#1635): a model failure told apart from a transport failure
 * @property simTime the simulated time of the cycle
 * @property skippedTrains k, the trains the skipped-trains note of #1413 names after this cycle
 */
data class LastSilentCycle(
	val cause: SilentCycleCause,
	val simTime: Double,
	val skippedTrains: Int
)

/**
 * Where the LLM arm publishes its last silent cycle for the dispatcher dock (Issue #1624). The writer is
 * `KoogAgentPlanAdapter` on the dispatcher thread, after it recorded the cycle in the skipped-trains note; the dock
 * reads [latest] on the event dispatch thread. One volatile immutable value: no lock, no wait.
 *
 * @since Issue #1624 (Goal 9B SP10.8)
 */
class SilentCycleBoard {
	/** The last silent cycle, `null` until a cycle was silent; an acting cycle leaves it as it is. */
	@Volatile
	var latest: LastSilentCycle? = null
		private set

	/** Publishes [cycle] as the last silent cycle. */
	fun publish(cycle: LastSilentCycle) {
		latest = cycle
	}
}
