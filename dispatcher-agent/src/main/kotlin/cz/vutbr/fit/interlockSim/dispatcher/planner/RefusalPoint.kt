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
 * Where a refusal of an [ActionOutcome] was decided, when the run JSON counts it apart (Issue #1572, ruling R37 Q3).
 * A denial's own `DenialStage` is a property of its code; this is a property of the event.
 *
 * @since Issue #1572 (Goal 9B)
 */
enum class RefusalPoint {
	/**
	 * The translator refused the command at N, the snapshot it read (stage N): the routing thread's refusals and the
	 * inline translator's. A refusal at the drain (D) is not one: `STALE_SNAPSHOT`, a held reroute replacement, a
	 * skipped duplicate, the executor's refusals.
	 */
	TRANSLATION
}
